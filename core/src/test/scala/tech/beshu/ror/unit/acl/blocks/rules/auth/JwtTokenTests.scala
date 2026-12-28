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
package tech.beshu.ror.unit.acl.blocks.rules.auth

import eu.timepit.refined.types.string.NonEmptyString
import monix.eval.Task
import org.scalamock.scalatest.MockFactory
import org.scalatest.Inside
import org.scalatest.wordspec.AnyWordSpec
import tech.beshu.ror.accesscontrol.blocks.BlockContext.GeneralIndexRequestBlockContext
import tech.beshu.ror.accesscontrol.blocks.Decision.Denied.Cause
import tech.beshu.ror.accesscontrol.blocks.Decision.Denied.Cause.{AuthenticationFailed, GroupsAuthorizationFailed}
import tech.beshu.ror.accesscontrol.blocks.definitions.*
import tech.beshu.ror.accesscontrol.blocks.definitions.ExternalAuthenticationService.{AuthenticationResult, Name}
import tech.beshu.ror.accesscontrol.blocks.definitions.JwtDef.{GroupsConfig, SignatureCheckMethod}
import tech.beshu.ror.accesscontrol.blocks.metadata.BlockMetadata
import tech.beshu.ror.accesscontrol.blocks.rules.Rule
import tech.beshu.ror.accesscontrol.blocks.rules.auth.{JwtAuthRule, JwtAuthenticationRule, JwtAuthorizationRule}
import tech.beshu.ror.accesscontrol.blocks.{Block, BlockContext}
import tech.beshu.ror.accesscontrol.domain
import tech.beshu.ror.accesscontrol.domain.AuthorizationTokenDef.AllowedPrefix.StrictlyDefined
import tech.beshu.ror.accesscontrol.domain.AuthorizationTokenPrefix.{Exact, bearer}
import tech.beshu.ror.accesscontrol.domain.GroupIdLike.{GroupId, GroupIdPattern}
import tech.beshu.ror.accesscontrol.domain.Jwt.ClaimName
import tech.beshu.ror.accesscontrol.domain.LoggedUser.DirectlyLoggedUser
import tech.beshu.ror.accesscontrol.domain.{Jwt as _, *}
import tech.beshu.ror.mocks.MockRequestContext
import tech.beshu.ror.syntax.*
import tech.beshu.ror.utils.RefinedUtils.positiveFiniteDuration
import tech.beshu.ror.utils.TestsUtils.*
import tech.beshu.ror.utils.WithDummyRequestIdSupport
import tech.beshu.ror.utils.misc.JwtUtils.*
import tech.beshu.ror.utils.misc.Random
import tech.beshu.ror.utils.uniquelist.UniqueNonEmptyList

import java.security.Key
import java.util.concurrent.TimeUnit
import scala.language.postfixOps

class JwtAuthenticationRuleTokenTests extends JwtTokenTests[JwtAuthenticationRule, AuthenticationJwtDef] {

  override protected def ruleName: String = "jwt_authentication"

  override protected def createJwtDef(
      id: JwtDef.Name,
      authorizationTokenDef: AuthorizationTokenDef,
      checkMethod: SignatureCheckMethod,
      userClaim: ClaimName,
      groupsConfig: GroupsConfig
  ): AuthenticationJwtDef =
    AuthenticationJwtDef(id, authorizationTokenDef, checkMethod, userClaim)

  override protected def createRule(jwtDef: AuthenticationJwtDef): JwtAuthenticationRule =
    new JwtAuthenticationRule(JwtAuthenticationRule.Settings(jwtDef), CaseSensitivity.Enabled)

  override protected def expectedLoggedUser(user: NonEmptyString): Option[LoggedUser] =
    Some(LoggedUser.DirectlyLoggedUser(User.Id(user)))

  override protected def expectedCurrentGroup: Option[GroupId] = None

  override protected def badJwtRelatedDeniedCauseCreator: String => Cause = AuthenticationFailed.apply
  override protected def externalJwtVerifierRelatedDeniedCauseCreator: String => Cause = AuthenticationFailed.apply
}

class JwtAuthorizationRuleTokenTests extends JwtTokenTests[JwtAuthorizationRule, AuthorizationJwtDef] {
  override protected def ruleName: String = "jwt_authorization"

  override protected def createJwtDef(
      id: JwtDef.Name,
      authorizationTokenDef: AuthorizationTokenDef,
      checkMethod: SignatureCheckMethod,
      userClaim: ClaimName,
      groupsConfig: GroupsConfig
  ): AuthorizationJwtDef =
    AuthorizationJwtDef(id, authorizationTokenDef, checkMethod, groupsConfig)

  override protected def createRule(jwtDef: AuthorizationJwtDef): JwtAuthorizationRule =
    new JwtAuthorizationRule(
      JwtAuthorizationRule.Settings(
        jwtDef,
        GroupsLogic.AnyOf(GroupIds(UniqueNonEmptyList.of(GroupIdPattern.fromNes(nes("*")))))
      )
    )

  override protected def expectedLoggedUser(user: NonEmptyString): Option[LoggedUser] = None

  override protected def expectedCurrentGroup: Option[GroupId] = Some(GroupId(nes("group1")))

  override protected def badJwtRelatedDeniedCauseCreator: String => Cause = GroupsAuthorizationFailed.apply
  override protected def externalJwtVerifierRelatedDeniedCauseCreator: String => Cause = GroupsAuthorizationFailed.apply
}

class JwtAuthRuleTokenTests extends JwtTokenTests[JwtAuthRule, AuthJwtDef] {
  override protected def ruleName: String = "jwt_auth"

  override protected def createJwtDef(
      id: JwtDef.Name,
      authorizationTokenDef: AuthorizationTokenDef,
      checkMethod: SignatureCheckMethod,
      userClaim: ClaimName,
      groupsConfig: GroupsConfig
  ): AuthJwtDef =
    AuthJwtDef(id, authorizationTokenDef, checkMethod, userClaim, groupsConfig)

  override protected def createRule(jwtDef: AuthJwtDef): JwtAuthRule = {
    val authentication = new JwtAuthenticationRule(JwtAuthenticationRule.Settings(jwtDef), CaseSensitivity.Enabled)
    val authorization = new JwtAuthorizationRule(
      JwtAuthorizationRule.Settings(
        jwtDef,
        GroupsLogic.AnyOf(GroupIds(UniqueNonEmptyList.of(GroupIdPattern.fromNes(nes("*")))))
      )
    )
    new JwtAuthRule(authentication, authorization)
  }

  override protected def expectedLoggedUser(user: NonEmptyString): Option[LoggedUser] =
    Some(LoggedUser.DirectlyLoggedUser(User.Id(user)))

  override protected def expectedCurrentGroup: Option[GroupId] =
    Some(GroupId(nes("group1")))

  override protected def badJwtRelatedDeniedCauseCreator: String => Cause = AuthenticationFailed.apply
  override protected def externalJwtVerifierRelatedDeniedCauseCreator: String => Cause = GroupsAuthorizationFailed.apply
}

trait JwtTokenTests[RULE <: Rule, DEF <: JwtDef]
    extends AnyWordSpec
    with MockFactory
    with Inside
    with BlockContextAssertion
    with WithDummyRequestIdSupport {

  protected def ruleName: String

  protected def createJwtDef(
      id: JwtDef.Name,
      authorizationTokenDef: AuthorizationTokenDef,
      checkMethod: SignatureCheckMethod,
      userClaim: ClaimName,
      groupsConfig: GroupsConfig
  ): DEF

  protected def createRule(jwtDef: DEF): RULE

  protected def expectedLoggedUser(user: NonEmptyString): Option[LoggedUser]

  protected def expectedCurrentGroup: Option[GroupId]

  protected def badJwtRelatedDeniedCauseCreator: String => Cause
  protected def externalJwtVerifierRelatedDeniedCauseCreator: String => Cause

  s"A $ruleName rule using jwt token" should {
    "match" when {
      "token has valid HS256 signature" in {
        val secret: Key = Random.generateHmacRandomKey
        val jwt = Jwt(secret, claims = List("userId" := "user", "groups" := List("group1", "group2")))
        assertMatchRule(
          configuredJwtDef = createJwtDef(
            JwtDef.Name("test"),
            AuthorizationTokenDef(Header.Name.authorization, StrictlyDefined(bearer)),
            SignatureCheckMethod.Hmac(secret.getEncoded),
            domain.Jwt.ClaimName(jsonPathFrom("userId")),
            GroupsConfig(domain.Jwt.ClaimName(jsonPathFrom("groups")), None),
          ),
          tokenHeader = bearerHeader(jwt)
        ) { blockContext =>
          assertBlockContext(blockContext)(
            jwt = Some(domain.Jwt.Payload(domain.Jwt.Claims(jwt.defaultClaims()))),
            loggedUser = expectedLoggedUser("user"),
            currentGroup = expectedCurrentGroup,
          )
        }
      }
      "token has valid RS256 signature" in {
        val (pub, secret) = Random.generateRsaRandomKeys
        val jwt = Jwt(secret, claims = List("userId" := "user", "groups" := List("group1", "group2")))
        assertMatchRule(
          configuredJwtDef = createJwtDef(
            JwtDef.Name("test"),
            AuthorizationTokenDef(Header.Name.authorization, StrictlyDefined(bearer)),
            SignatureCheckMethod.Rsa(pub),
            domain.Jwt.ClaimName(jsonPathFrom("userId")),
            GroupsConfig(domain.Jwt.ClaimName(jsonPathFrom("groups")), None),
          ),
          tokenHeader = bearerHeader(jwt)
        ) { blockContext =>
          assertBlockContext(blockContext)(
            jwt = Some(domain.Jwt.Payload(domain.Jwt.Claims(jwt.defaultClaims()))),
            loggedUser = expectedLoggedUser("user"),
            currentGroup = expectedCurrentGroup,
          )
        }
      }
      "token has no signature and external auth service returns true" in {
        val jwt = Jwt(claims = List("userId" := "user", "groups" := List("group1", "group2")))
        assertMatchRule(
          configuredJwtDef = createJwtDef(
            JwtDef.Name("test"),
            AuthorizationTokenDef(Header.Name.authorization, StrictlyDefined(bearer)),
            SignatureCheckMethod.NoCheck(
              authService(
                rawToken = jwt.stringify(),
                authenticated = Right(DirectlyLoggedUser(User.Id("user")))
              )
            ),
            domain.Jwt.ClaimName(jsonPathFrom("userId")),
            GroupsConfig(domain.Jwt.ClaimName(jsonPathFrom("groups")), None),
          ),
          tokenHeader = bearerHeader(jwt)
        ) { blockContext =>
          assertBlockContext(blockContext)(
            jwt = Some(domain.Jwt.Payload(domain.Jwt.Claims(jwt.defaultClaims()))),
            loggedUser = expectedLoggedUser("user"),
            currentGroup = expectedCurrentGroup,
          )
        }
      }
      "token has a RS256 signature that ROR does not check and external auth service returns true" in {
        val (_, secret) = Random.generateRsaRandomKeys
        val jwt = Jwt(secret, claims = List("userId" := "user", "groups" := List("group1", "group2")))
        assertMatchRule(
          configuredJwtDef = createJwtDef(
            JwtDef.Name("test"),
            AuthorizationTokenDef(Header.Name.authorization, StrictlyDefined(bearer)),
            SignatureCheckMethod.NoCheck(
              authService(
                rawToken = jwt.stringify(),
                authenticated = Right(DirectlyLoggedUser(User.Id("user")))
              )
            ),
            domain.Jwt.ClaimName(jsonPathFrom("userId")),
            GroupsConfig(domain.Jwt.ClaimName(jsonPathFrom("groups")), None),
          ),
          tokenHeader = bearerHeader(jwt)
        ) { blockContext =>
          assertBlockContext(blockContext)(
            jwt = Some(domain.Jwt.Payload(domain.Jwt.Claims(jwt.defaultClaims()))),
            loggedUser = expectedLoggedUser("user"),
            currentGroup = expectedCurrentGroup,
          )
        }
      }
      "token has no signature and external auth service state is cached" in {
        val validJwt = Jwt(claims = List("userId" := "testuser", "groups" := List("group1", "group2")))
        val invalidJwt = Jwt(claims = List("userId" := "invalid_user", "groups" := List("group1", "group2")))
        val authService = cachedAuthService(validJwt.stringify(), invalidJwt.stringify())
        val jwtDef = createJwtDef(
          JwtDef.Name("test"),
          AuthorizationTokenDef(Header.Name.authorization, StrictlyDefined(bearer)),
          SignatureCheckMethod.NoCheck(authService),
          domain.Jwt.ClaimName(jsonPathFrom("userId")),
          GroupsConfig(domain.Jwt.ClaimName(jsonPathFrom("groups")), None),
        )

        def checkValidToken(): Unit = assertMatchRule(
          configuredJwtDef = jwtDef,
          tokenHeader = bearerHeader(validJwt)
        ) { blockContext =>
          assertBlockContext(blockContext)(
            jwt = Some(domain.Jwt.Payload(domain.Jwt.Claims(validJwt.defaultClaims()))),
            loggedUser = expectedLoggedUser("testuser"),
            currentGroup = expectedCurrentGroup,
          )
        }

        def checkInvalidToken(): Unit = assertNotMatchRule(
          configuredJwtDef = jwtDef,
          tokenHeader = bearerHeader(invalidJwt),
          denialCause = externalJwtVerifierRelatedDeniedCauseCreator("mocked - auth failed")
        )

        checkValidToken()
        checkValidToken()
        checkInvalidToken()
        checkValidToken()
      }
      "custom authorization header is used" in {
        val key: Key = Random.generateHmacRandomKey
        val jwt = Jwt(
          key,
          claims = List(
            "userId" := "user1",
            "groups" := List("group1", "group2")
          )
        )
        assertMatchRule(
          configuredJwtDef = createJwtDef(
            JwtDef.Name("test"),
            AuthorizationTokenDef(Header.Name("x-jwt-custom-header"), StrictlyDefined(bearer)),
            SignatureCheckMethod.Hmac(key.getEncoded),
            domain.Jwt.ClaimName(jsonPathFrom("userId")),
            GroupsConfig(domain.Jwt.ClaimName(jsonPathFrom("groups")), None)
          ),
          tokenHeader = bearerHeader("x-jwt-custom-header", jwt)
        ) { blockContext =>
          assertBlockContext(blockContext)(
            jwt = Some(domain.Jwt.Payload(domain.Jwt.Claims(jwt.defaultClaims()))),
            loggedUser = expectedLoggedUser("user1"),
            currentGroup = expectedCurrentGroup,
          )
        }
      }
      "custom authorization token prefix is used" in {
        val key: Key = Random.generateHmacRandomKey
        val jwt = Jwt(
          key,
          claims = List(
            "userId" := "user1",
            "groups" := List("group1", "group2")
          )
        )
        assertMatchRule(
          configuredJwtDef = createJwtDef(
            JwtDef.Name("test"),
            AuthorizationTokenDef(Header.Name("x-jwt-custom-header"), StrictlyDefined(Exact("MyPrefix"))),
            SignatureCheckMethod.Hmac(key.getEncoded),
            domain.Jwt.ClaimName(jsonPathFrom("userId")),
            GroupsConfig(domain.Jwt.ClaimName(jsonPathFrom("groups")), None)
          ),
          tokenHeader = new Header(
            Header.Name("x-jwt-custom-header"),
            NonEmptyString.unsafeFrom(s"MyPrefix ${jwt.stringify()}")
          )
        ) { blockContext =>
          assertBlockContext(blockContext)(
            jwt = Some(domain.Jwt.Payload(domain.Jwt.Claims(jwt.defaultClaims()))),
            loggedUser = expectedLoggedUser("user1"),
            currentGroup = expectedCurrentGroup,
          )
        }
      }
    }
    "not match" when {
      "token has invalid HS256 signature" in {
        val key1: Key = Random.generateHmacRandomKey
        val key2: Key = Random.generateHmacRandomKey
        val jwt2 = Jwt(key2, claims = List("groups" := List("group1", "group2")))
        assertNotMatchRule(
          configuredJwtDef = createJwtDef(
            JwtDef.Name("test"),
            AuthorizationTokenDef(Header.Name.authorization, StrictlyDefined(bearer)),
            SignatureCheckMethod.Hmac(key1.getEncoded),
            domain.Jwt.ClaimName(jsonPathFrom("userId")),
            GroupsConfig(domain.Jwt.ClaimName(jsonPathFrom("groups")), None),
          ),
          tokenHeader = bearerHeader(jwt2),
          denialCause = badJwtRelatedDeniedCauseCreator("Invalid JWT token")
        )
      }
      "token has invalid RS256 signature" in {
        val (pub, _) = Random.generateRsaRandomKeys
        val (_, secret) = Random.generateRsaRandomKeys
        val jwt = Jwt(secret, claims = List.empty)
        assertNotMatchRule(
          configuredJwtDef = createJwtDef(
            JwtDef.Name("test"),
            AuthorizationTokenDef(Header.Name.authorization, StrictlyDefined(bearer)),
            SignatureCheckMethod.Rsa(pub),
            domain.Jwt.ClaimName(jsonPathFrom("userId")),
            GroupsConfig(domain.Jwt.ClaimName(jsonPathFrom("groups")), None),
          ),
          tokenHeader = bearerHeader(jwt),
          denialCause = badJwtRelatedDeniedCauseCreator("Invalid JWT token")
        )
      }
      "token has no signature but external auth service returns false" in {
        val jwt = Jwt(claims = List("userId" := "user", "groups" := List("group1", "group2")))
        assertNotMatchRule(
          configuredJwtDef = createJwtDef(
            JwtDef.Name("test"),
            AuthorizationTokenDef(Header.Name.authorization, StrictlyDefined(bearer)),
            SignatureCheckMethod.NoCheck(
              authService(
                rawToken = jwt.stringify(),
                authenticated = Left(AuthenticationFailed("mocked - JWT verification failed"))
              )
            ),
            domain.Jwt.ClaimName(jsonPathFrom("userId")),
            GroupsConfig(domain.Jwt.ClaimName(jsonPathFrom("groups")), None),
          ),
          tokenHeader = bearerHeader(jwt),
          denialCause = externalJwtVerifierRelatedDeniedCauseCreator("mocked - JWT verification failed")
        )
      }
      "token is invalid and cannot be parsed" in {
        val secret: Key = Random.generateHmacRandomKey
        assertNotMatchRule(
          configuredJwtDef = createJwtDef(
            JwtDef.Name("test"),
            AuthorizationTokenDef(Header.Name.authorization, StrictlyDefined(bearer)),
            SignatureCheckMethod.Hmac(secret.getEncoded),
            domain.Jwt.ClaimName(jsonPathFrom("userId")),
            GroupsConfig(domain.Jwt.ClaimName(jsonPathFrom("groups")), None),
          ),
          tokenHeader = bearerHeader("INVALID_JWT_TOKEN"),
          denialCause = badJwtRelatedDeniedCauseCreator("Invalid JWT token")
        )
      }
    }
  }

  private def assertMatchRule(configuredJwtDef: DEF, tokenHeader: Header, preferredGroupId: Option[GroupId] = None)(
      blockContextAssertion: BlockContext => Unit
  ): Unit =
    assertRule(configuredJwtDef, tokenHeader, preferredGroupId, RuleCheckAssertion.RulePermitted(blockContextAssertion))

  private def assertNotMatchRule(
      configuredJwtDef: DEF,
      tokenHeader: Header,
      preferredGroupId: Option[GroupId] = None,
      denialCause: Cause
  ): Unit =
    assertRule(configuredJwtDef, tokenHeader, preferredGroupId, RuleCheckAssertion.RuleDenied(denialCause))

  private def assertRule(
      configuredJwtDef: DEF,
      tokenHeader: Header,
      preferredGroup: Option[GroupId],
      assertion: RuleCheckAssertion
  ): Unit = {
    val rule = createRule(configuredJwtDef)

    val requestContext = MockRequestContext.indices.withHeaders(
      preferredGroup.map(_.toCurrentGroupHeader).toSeq :+ tokenHeader
    )
    val blockContext = GeneralIndexRequestBlockContext(
      block = mock[Block],
      requestContext = requestContext,
      blockMetadata = BlockMetadata.from(requestContext),
      responseHeaders = Set.empty,
      responseTransformations = List.empty,
      filteredIndices = Set.empty,
      allAllowedIndices = Set.empty,
      allAllowedClusters = Set.empty
    )
    rule.checkAndAssert(blockContext, assertion)
  }

  private def authService(rawToken: String, authenticated: AuthenticationResult) = {
    val service = mock[ExternalAuthenticationService]
    (service
      .authenticate(_: Credentials)(_: RequestId))
      .expects(where { (credentials: Credentials, _) =>
        credentials.secret === PlainTextSecret(NonEmptyString.unsafeFrom(rawToken))
      })
      .returning(Task.now(authenticated))
    service
  }

  private def cachedAuthService(authenticatedToken: String, unauthenticatedToken: String) = {
    val service = mock[ExternalAuthenticationService]
    (service
      .authenticate(_: Credentials)(_: RequestId))
      .expects(where { (credentials: Credentials, _) =>
        credentials.secret === PlainTextSecret(NonEmptyString.unsafeFrom(authenticatedToken))
      })
      .returning(Task.now(Right(DirectlyLoggedUser(User.Id("testuser")))))
      .once()
    (service
      .authenticate(_: Credentials)(_: RequestId))
      .expects(where { (credentials: Credentials, _) =>
        credentials.secret === PlainTextSecret(NonEmptyString.unsafeFrom(unauthenticatedToken))
      })
      .returning(Task.now(Left(AuthenticationFailed("mocked - auth failed"))))
      .once()
    (() => service.id)
      .expects()
      .returning(Name("external_service"))
    (() => service.serviceTimeout)
      .expects()
      .anyNumberOfTimes()
      .returning(positiveFiniteDuration(10, TimeUnit.SECONDS))
    val ttl = positiveFiniteDuration(1, TimeUnit.HOURS)
    new CacheableExternalAuthenticationServiceDecorator(service, ttl)
  }

}
