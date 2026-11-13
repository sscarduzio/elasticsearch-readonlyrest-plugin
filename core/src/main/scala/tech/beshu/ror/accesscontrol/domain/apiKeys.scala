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
package tech.beshu.ror.accesscontrol.domain

import cats.implicits.*
import eu.timepit.refined.types.string.NonEmptyString
import io.circe.parser
import tech.beshu.ror.accesscontrol.blocks.metadata.BlockMetadata
import tech.beshu.ror.accesscontrol.domain.LoggedUser.{DirectlyLoggedUser, ImpersonatedUser}

import java.util as ju

final case class ApiKeyId(value: NonEmptyString)

object ApiKeyId {
  def from(value: String): Option[ApiKeyId] = NonEmptyString.from(value).toOption.map(ApiKeyId.apply)
}

// An API key as ES stores it. The metadata is the map that ES gives, so it can hold nested maps and lists.
final case class StoredApiKey(id: ApiKeyId, metadata: ju.Map[String, AnyRef]) {
  def owner: Option[User.Id] = ApiKeyRorMetadata.ownerFrom(metadata)
  def rorObject: Option[AnyRef] = ApiKeyRorMetadata.rorObjectFrom(metadata)
}

// ROR keeps the owner of an API key in the `_ror` object of the API key metadata.
// ES rejects client metadata keys that start with `_`. Thus only ROR can write this object.
object ApiKeyRorMetadata {
  val key: String = "_ror"
  val ownerKey: String = "owner"
  val ownerField: String = s"metadata.$key.$ownerKey"

  // The metadata JSON is the JSON object that ES keeps as the API key metadata.
  def ownerFromJson(metadataJson: String): Option[User.Id] =
    parser
      .parse(metadataJson)
      .toOption
      .flatMap(_.hcursor.downField(key).downField(ownerKey).as[String].toOption)
      .flatMap(userIdFrom)

  def ownerFrom(metadata: ju.Map[String, AnyRef]): Option[User.Id] =
    rorObjectFrom(metadata)
      .collect { case ror: ju.Map[?, ?] => ror.get(ownerKey) }
      .collect { case owner: String => owner }
      .flatMap(userIdFrom)

  def rorObjectFrom(metadata: ju.Map[String, AnyRef]): Option[AnyRef] =
    Option(metadata).flatMap(m => Option(m.get(key)))

  // Gives a copy of the metadata with a `_ror` object that holds the owner. The metadata can be null.
  def withOwner(metadata: ju.Map[String, AnyRef], owner: User.Id): ju.Map[String, AnyRef] = {
    val ror = new ju.LinkedHashMap[String, AnyRef]()
    ror.put(ownerKey, owner.value.value)
    withRorObject(metadata, ror)
  }

  // Gives a copy of the metadata with the given `_ror` object. The metadata can be null.
  def withRorObject(metadata: ju.Map[String, AnyRef], rorObject: AnyRef): ju.Map[String, AnyRef] = {
    val result = new ju.LinkedHashMap[String, AnyRef]()
    Option(metadata).foreach(result.putAll)
    result.put(key, rorObject)
    result
  }

  // Gives a copy of the metadata with no `_ror` object. The metadata can be null.
  def withoutRorObject(metadata: ju.Map[String, AnyRef]): ju.Map[String, AnyRef] = {
    val result = new ju.LinkedHashMap[String, AnyRef]()
    Option(metadata).foreach(result.putAll)
    result.remove(key)
    result
  }

  private def userIdFrom(value: String) = NonEmptyString.from(value).toOption.map(User.Id.apply)
}

sealed trait ApiKeyCaller

object ApiKeyCaller {
  // An admin manages all API keys
  case object Admin extends ApiKeyCaller
  // A regular user manages only the API keys that the user owns
  final case class Regular(id: User.Id) extends ApiKeyCaller
  // A caller with no logged user manages no API keys
  case object Anonymous extends ApiKeyCaller
}

// ES sees each caller as the same internal user. Thus ROR does the owner checks of the API key actions.
// A logged user manages all API keys when the matched block sets the Kibana access `admin` or `unrestricted` with a
// `kibana` or `kibana_access` rule. The default Kibana access of a block without such a rule does not count.
final class ApiKeyManagementPolicy(val userIdCaseSensitivity: CaseSensitivity) {

  private implicit val caseSensitivity: CaseSensitivity = userIdCaseSensitivity

  def callerFrom(blockMetadata: BlockMetadata): ApiKeyCaller =
    blockMetadata.loggedUser.map(_.id) match {
      case Some(_) if managesAllApiKeys(blockMetadata.kibanaPolicy.map(_.access)) => ApiKeyCaller.Admin
      case Some(id)                                                               => ApiKeyCaller.Regular(id)
      case None                                                                   => ApiKeyCaller.Anonymous
    }

  private def managesAllApiKeys(kibanaAccess: Option[KibanaAccess]) = kibanaAccess match {
    case Some(KibanaAccess.Admin | KibanaAccess.Unrestricted(true))                             => true
    case Some(KibanaAccess.Unrestricted(false))                                                 => false
    case Some(KibanaAccess.RO | KibanaAccess.ROStrict | KibanaAccess.RW | KibanaAccess.ApiOnly) => false
    case None                                                                                   => false
  }

  def mayManage(caller: ApiKeyCaller, keyOwner: Option[User.Id]): Boolean = caller match {
    case ApiKeyCaller.Admin       => true
    case ApiKeyCaller.Regular(id) => keyOwner.exists(_ === id)
    case ApiKeyCaller.Anonymous   => false
  }

  def mayManage(caller: ApiKeyCaller, metadata: ju.Map[String, AnyRef]): Boolean =
    mayManage(caller, ApiKeyRorMetadata.ownerFrom(metadata))

  // Gives the owner of a new API key, or the reason why the caller cannot create it.
  def ownerOfNewKey(blockMetadata: BlockMetadata): Either[String, Option[User.Id]] =
    (blockMetadata.loggedUser, blockMetadata.apiKey) match {
      case (_, Some(_)) =>
        Left("A request that an API key authenticates cannot create an API key")
      case (Some(ImpersonatedUser(_, _)), None) =>
        Left("An impersonated user cannot create an API key")
      case (Some(DirectlyLoggedUser(id)), None) =>
        Right(Some(id))
      case (None, None) =>
        Right(None)
    }

}
