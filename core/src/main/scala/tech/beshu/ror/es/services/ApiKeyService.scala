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
package tech.beshu.ror.es.services

import monix.eval.Task
import tech.beshu.ror.accesscontrol.domain.*
import tech.beshu.ror.accesscontrol.utils.AsyncCacheableAction
import tech.beshu.ror.es.services.ApiKeyService.ApiKeyValidationResult
import tech.beshu.ror.utils.uniquelist.UniqueNonEmptyList

trait ApiKeyService {

  def validateToken(token: AuthorizationToken)(
      implicit requestId: RequestId
  ): Task[ApiKeyValidationResult]

  // Gives the stored API keys with the given IDs. The result has no entry for an ID that ES does not know.
  def findApiKeys(ids: UniqueNonEmptyList[ApiKeyId])(
      implicit requestId: RequestId
  ): Task[Map[ApiKeyId, StoredApiKey]]

}

object ApiKeyService {

  sealed trait ApiKeyValidationResult

  object ApiKeyValidationResult {
    case object Invalid extends ApiKeyValidationResult

    final case class Valid(id: ApiKeyId, name: String, owner: Option[User.Id]) extends ApiKeyValidationResult

    // The metadata JSON is the API key metadata from the ES authentication result
    def from(id: String, name: String, metadataJson: Option[String]): ApiKeyValidationResult =
      ApiKeyId.from(id) match {
        case Some(apiKeyId) => Valid(apiKeyId, name, metadataJson.flatMap(ApiKeyRorMetadata.ownerFromJson))
        case None           => Invalid
      }

  }

}

// ROR makes a new decorator for each request. Thus a revoked API key stops working at once.
class CacheableApiKeyServiceDecorator(underlying: ApiKeyService) extends ApiKeyService {

  private lazy val cacheableValidateToken = new AsyncCacheableAction[AuthorizationToken, ApiKeyValidationResult](
    action = (token, requestId) => underlying.validateToken(token)(requestId)
  )

  private lazy val cacheableFindApiKeys =
    new AsyncCacheableAction[UniqueNonEmptyList[ApiKeyId], Map[ApiKeyId, StoredApiKey]](
      action = (ids, requestId) => underlying.findApiKeys(ids)(requestId)
    )

  override def validateToken(token: AuthorizationToken)(
      implicit requestId: RequestId
  ): Task[ApiKeyValidationResult] =
    cacheableValidateToken.call(token)

  override def findApiKeys(ids: UniqueNonEmptyList[ApiKeyId])(
      implicit requestId: RequestId
  ): Task[Map[ApiKeyId, StoredApiKey]] =
    cacheableFindApiKeys.call(ids)

}
