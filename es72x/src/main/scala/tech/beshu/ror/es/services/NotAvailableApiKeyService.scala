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
import tech.beshu.ror.accesscontrol.domain.{ApiKeyId, AuthorizationToken, RequestId, StoredApiKey}
import tech.beshu.ror.es.services.ApiKeyService.ApiKeyValidationResult
import tech.beshu.ror.utils.uniquelist.UniqueNonEmptyList

object NotAvailableApiKeyService extends ApiKeyService {

  override def validateToken(token: AuthorizationToken)(
      implicit requestId: RequestId
  ): Task[ApiKeyValidationResult] = Task.raiseError(notAvailableError)

  override def findApiKeys(ids: UniqueNonEmptyList[ApiKeyId])(
      implicit requestId: RequestId
  ): Task[Map[ApiKeyId, StoredApiKey]] = Task.raiseError(notAvailableError)

  private def notAvailableError =
    new Exception("ApiKey Service is not available in ROR version for your Elasticsearch version")

}
