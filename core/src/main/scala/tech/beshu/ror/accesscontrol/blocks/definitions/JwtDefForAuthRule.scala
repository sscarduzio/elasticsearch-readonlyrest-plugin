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
package tech.beshu.ror.accesscontrol.blocks.definitions

import cats.{Eq, Show}
import eu.timepit.refined.types.string.NonEmptyString
import tech.beshu.ror.accesscontrol.blocks.definitions.JwtDef.{GroupsConfig, Name, SignatureCheckMethod}
import tech.beshu.ror.accesscontrol.domain.{AuthorizationTokenDef, Jwt}
import tech.beshu.ror.accesscontrol.factory.decoders.definitions.Definitions.Item
import tech.beshu.ror.accesscontrol.utils.JwtParser

import java.security.PublicKey

sealed trait JwtDef extends Item {
  override type Id = Name
  override val idShow: Show[Name] = Show.show(_.value.value)

  override def id: Name

  def authorizationTokenDef: AuthorizationTokenDef
  def checkMethod: SignatureCheckMethod

  lazy val parser: JwtParser = JwtParser.withKeyErrorLogged(s"JWT definition '${idShow.show(id)}'") {
    checkMethod match {
      case SignatureCheckMethod.NoCheck(_)   => JwtParser.withoutSignatureCheck
      case SignatureCheckMethod.Hmac(rawKey) => JwtParser.hmac(rawKey)
      case SignatureCheckMethod.Rsa(pubKey)  => JwtParser.rsa(pubKey)
      case SignatureCheckMethod.Ec(pubKey)   => JwtParser.ec(pubKey)
    }
  }

}

object JwtDef {
  final case class Name(value: NonEmptyString)

  sealed trait SignatureCheckMethod

  object SignatureCheckMethod {
    final case class NoCheck(service: ExternalAuthenticationService) extends SignatureCheckMethod
    final case class Hmac(key: Array[Byte]) extends SignatureCheckMethod
    final case class Rsa(pubKey: PublicKey) extends SignatureCheckMethod
    final case class Ec(pubKey: PublicKey) extends SignatureCheckMethod
  }

  final case class GroupsConfig(idsClaim: Jwt.ClaimName, namesClaim: Option[Jwt.ClaimName])

  implicit val nameEq: Eq[Name] = Eq.fromUniversalEquals
}

trait JwtDefForAuthentication extends JwtDef {
  def userClaim: Jwt.ClaimName
}

trait JwtDefForAuthorization extends JwtDef {
  def groupsConfig: GroupsConfig
}

trait JwtDefForAuth extends JwtDefForAuthentication with JwtDefForAuthorization

final case class AuthenticationJwtDef(
    override val id: Name,
    authorizationTokenDef: AuthorizationTokenDef,
    checkMethod: SignatureCheckMethod,
    userClaim: Jwt.ClaimName
) extends JwtDefForAuthentication

final case class AuthorizationJwtDef(
    override val id: Name,
    authorizationTokenDef: AuthorizationTokenDef,
    checkMethod: SignatureCheckMethod,
    groupsConfig: GroupsConfig
) extends JwtDefForAuthorization

final case class AuthJwtDef(
    override val id: Name,
    authorizationTokenDef: AuthorizationTokenDef,
    checkMethod: SignatureCheckMethod,
    userClaim: Jwt.ClaimName,
    groupsConfig: GroupsConfig
) extends JwtDefForAuth
