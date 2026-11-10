/*
 *    This file is part of ReadonlyREST.
 *
 *    ReadonlyREST is free software: you can redistribute it and/or modify
 *    it under the terms of the GNU General Public License as published by
 *    the Free Software Foundation, either version 3 of the License, or
 *    (at your option) any later version.
 *
 *    ReadonlyREST is distributed in the hope that it will be useful,
 *    but WITHOUT ANY WARRANTY; without even the implied warranty of
 *    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *    GNU General Public License for more details.
 *
 *    You should have received a copy of the GNU General Public License
 *    along with ReadonlyREST.  If not, see http://www.gnu.org/licenses/
 */
package tech.beshu.ror.accesscontrol.blocks.rules.auth

import monix.eval.Task
import tech.beshu.ror.accesscontrol.blocks.Decision.Denied.Cause
import tech.beshu.ror.accesscontrol.blocks.Decision.{Denied, Permitted}
import tech.beshu.ror.accesscontrol.blocks.mocks.MocksProvider
import tech.beshu.ror.accesscontrol.blocks.rules.Rule
import tech.beshu.ror.accesscontrol.blocks.rules.Rule.RuleName
import tech.beshu.ror.accesscontrol.blocks.rules.auth.TokenAuthenticationRule.Settings
import tech.beshu.ror.accesscontrol.blocks.rules.auth.TokenAuthenticationRule.Settings.{TokenType, TokenUser}
import tech.beshu.ror.accesscontrol.blocks.rules.auth.base.BaseAuthenticationRule
import tech.beshu.ror.accesscontrol.blocks.rules.auth.base.impersonation.Impersonation
import tech.beshu.ror.accesscontrol.blocks.rules.auth.base.impersonation.SimpleAuthenticationImpersonationSupport.UserExistence
import tech.beshu.ror.accesscontrol.blocks.{BlockContext, BlockContextUpdater, Decision}
import tech.beshu.ror.accesscontrol.domain.*
import tech.beshu.ror.accesscontrol.domain.AvailableLocalUsers.Known
import tech.beshu.ror.accesscontrol.domain.LoggedUser.DirectlyLoggedUser
import tech.beshu.ror.accesscontrol.request.RequestContext.AuthorizationTokenRetrievingError
import tech.beshu.ror.es.services.ApiKeyService.ApiKeyValidationResult
import tech.beshu.ror.implicits.*

final class TokenAuthenticationRule(
    val settings: Settings,
    override implicit val userIdCaseSensitivity: CaseSensitivity,
    override val impersonation: Impersonation
) extends BaseAuthenticationRule {

  override val name: Rule.Name = TokenAuthenticationRule.Name.name

  override val localUsers: LocalUsers = settings.user match {
    case TokenUser.Fixed(user) => LocalUsers.Available(Known(user))
    case TokenUser.ApiKeyOwner => LocalUsers.NotAvailable
  }

  override def exists(user: User.Id, mocksProvider: MocksProvider)(
      implicit requestId: RequestId
  ): Task[UserExistence] = Task.now {
    settings.user match {
      case TokenUser.Fixed(fixedUser) if user === fixedUser => UserExistence.Exists
      case TokenUser.Fixed(_)                               => UserExistence.NotExist
      case TokenUser.ApiKeyOwner                            => UserExistence.CannotCheck
    }
  }

  override protected def tryToAuthenticateUser[B <: BlockContext: BlockContextUpdater](
      blockContext: B
  ): Task[Decision[B]] = {
    implicit val requestId: RequestId = blockContext.requestContext.id.toRequestId
    val tokenHeaderName = settings.tokenType match {
      case TokenType.StaticToken(tokenDef, _) => tokenDef.headerName
      case TokenType.ServiceToken(tokenDef)   => tokenDef.headerName
      case TokenType.ApiKey(tokenDef)         => tokenDef.headerName
    }
    val verification = settings.tokenType match {
      case tokenType: TokenType.StaticToken  => authenticateWithStaticToken(blockContext, tokenType)
      case tokenType: TokenType.ServiceToken => authenticateWithServiceToken(blockContext, tokenType)
      case tokenType: TokenType.ApiKey       => authenticateWithApiKey(blockContext, tokenType)
    }
    verification.map {
      case TokenVerificationResult.Valid =>
        settings.user match {
          case TokenUser.Fixed(user) =>
            Permitted(blockContext.withBlockMetadata(_.withLoggedUser(DirectlyLoggedUser(user))))
          case TokenUser.ApiKeyOwner =>
            Denied(Cause.AuthenticationFailed("The token has no owner"))
        }
      case TokenVerificationResult.ValidApiKey(apiKey) =>
        loggedUserOf(apiKey) match {
          case Some(user) =>
            Permitted(blockContext.withBlockMetadata(_.withLoggedUser(DirectlyLoggedUser(user)).withApiKey(apiKey.id)))
          case None =>
            Denied(Cause.AuthenticationFailed(s"API key '${apiKey.id.value.value.show}' has no owner"))
        }
      case TokenVerificationResult.Missing =>
        Denied(Cause.AuthenticationFailed(s"Token header '${tokenHeaderName.show}' is missing"))
      case TokenVerificationResult.Invalid =>
        Denied(Cause.AuthenticationFailed(s"Token header '${tokenHeaderName.show}' is invalid"))
      case TokenVerificationResult.Ambiguous =>
        Denied(Cause.AuthenticationFailed(s"Token header '${tokenHeaderName.show}' holds more than one value"))
    }
  }

  private def loggedUserOf(apiKey: ApiKeyValidationResult.Valid): Option[User.Id] =
    settings.user match {
      case TokenUser.Fixed(user) => Some(user)
      case TokenUser.ApiKeyOwner => apiKey.owner
    }

  private def authenticateWithStaticToken(blockContext: BlockContext, tokenType: TokenType.StaticToken) =
    Task.delay {
      blockContext.requestContext.headers.authorizationTokenBy(tokenType.tokenDef) match {
        case Right(token) if token == tokenType.token => TokenVerificationResult.Valid
        case Right(token)                             => TokenVerificationResult.Invalid
        case Left(error)                              => TokenVerificationResult.from(error)
      }
    }

  private def authenticateWithServiceToken(blockContext: BlockContext, tokenType: TokenType.ServiceToken)(
      implicit requestId: RequestId
  ) = {
    blockContext.requestContext.headers.authorizationTokenBy(tokenType.tokenDef) match {
      case Right(token) =>
        blockContext.requestContext.esServices.serviceAccountTokenService
          .validateToken(token)
          .map(TokenVerificationResult.from)
      case Left(error) =>
        Task.now(TokenVerificationResult.from(error))
    }
  }

  private def authenticateWithApiKey(blockContext: BlockContext, tokenType: TokenType.ApiKey)(
      implicit requestId: RequestId
  ) = {
    blockContext.requestContext.headers.authorizationTokenBy(tokenType.tokenDef) match {
      case Right(token) =>
        blockContext.requestContext.esServices.apiKeyService
          .validateToken(token)
          .map {
            case valid: ApiKeyValidationResult.Valid => TokenVerificationResult.ValidApiKey(valid)
            case ApiKeyValidationResult.Invalid      => TokenVerificationResult.Invalid
          }
      case Left(error) =>
        Task.now(TokenVerificationResult.from(error))
    }
  }

  private sealed trait TokenVerificationResult

  private object TokenVerificationResult {
    case object Valid extends TokenVerificationResult
    final case class ValidApiKey(apiKey: ApiKeyValidationResult.Valid) extends TokenVerificationResult
    case object Missing extends TokenVerificationResult
    case object Invalid extends TokenVerificationResult
    case object Ambiguous extends TokenVerificationResult

    def from(error: AuthorizationTokenRetrievingError): TokenVerificationResult = {
      error match {
        case AuthorizationTokenRetrievingError.MissingHeader   => TokenVerificationResult.Missing
        case AuthorizationTokenRetrievingError.AmbiguousHeader => TokenVerificationResult.Ambiguous
        case AuthorizationTokenRetrievingError.InvalidValue    => TokenVerificationResult.Invalid
      }
    }

    def from(authenticationResult: Boolean): TokenVerificationResult = {
      if (authenticationResult) {
        TokenVerificationResult.Valid
      } else {
        TokenVerificationResult.Invalid
      }
    }

  }

}

object TokenAuthenticationRule {

  implicit case object Name extends RuleName[TokenAuthenticationRule] {
    override val name: Rule.Name = Rule.Name("token_authentication")
  }

  final case class Settings(user: TokenUser, tokenType: TokenType)

  object Settings {
    sealed trait TokenUser

    object TokenUser {
      // Each valid token logs in the same user
      final case class Fixed(id: User.Id) extends TokenUser
      // A valid API key logs in the user that owns the API key
      case object ApiKeyOwner extends TokenUser
    }

    sealed trait TokenType

    object TokenType {
      final case class ServiceToken(tokenDef: AuthorizationTokenDef) extends TokenType
      final case class ApiKey(tokenDef: AuthorizationTokenDef) extends TokenType
      final case class StaticToken(tokenDef: AuthorizationTokenDef, token: AuthorizationToken) extends TokenType
    }

  }

}
