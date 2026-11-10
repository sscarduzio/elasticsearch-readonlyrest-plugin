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
package tech.beshu.ror.unit.es.services

import monix.eval.Task
import monix.execution.Scheduler.Implicits.global
import org.scalamock.scalatest.MockFactory
import org.scalatest.matchers.should.Matchers.*
import org.scalatest.wordspec.AnyWordSpec
import tech.beshu.ror.accesscontrol.domain.*
import tech.beshu.ror.es.services.ApiKeyService.ApiKeyValidationResult
import tech.beshu.ror.es.services.ApiKeyService.ApiKeyValidationResult.{Invalid, Valid}
import tech.beshu.ror.es.services.{ApiKeyService, CacheableApiKeyServiceDecorator}
import tech.beshu.ror.utils.RefinedUtils.nes
import tech.beshu.ror.utils.WithDummyRequestIdSupport
import tech.beshu.ror.utils.uniquelist.UniqueNonEmptyList

import java.util as ju

class CacheableApiKeyServiceDecoratorTest extends AnyWordSpec with MockFactory with WithDummyRequestIdSupport {

  "CacheableApiKeyServiceDecorator" when {
    "validateToken is called" should {
      "delegate to the underlying service and return its result" in {
        val decorator = new CacheableApiKeyServiceDecorator(mockFor(tokenA -> validKey))

        val result = decorator.validateToken(tokenA).runSyncUnsafe()

        result should be(validKey)
      }
      "call the underlying service only once for the same token" in {
        val decorator = new CacheableApiKeyServiceDecorator(mockFor(tokenA -> validKey))

        val result = for {
          r1 <- decorator.validateToken(tokenA)
          r2 <- decorator.validateToken(tokenA)
          r3 <- decorator.validateToken(tokenA)
        } yield {
          r1 should be(validKey)
          r2 should be(validKey)
          r3 should be(validKey)
        }
        result.runSyncUnsafe()
      }
      "call the underlying service separately for each distinct token" in {
        val decorator = new CacheableApiKeyServiceDecorator(mockFor(tokenA -> validKey, tokenB -> Invalid))

        val result = for {
          r1 <- decorator.validateToken(tokenA)
          r2 <- decorator.validateToken(tokenB)
          r3 <- decorator.validateToken(tokenA)
          r4 <- decorator.validateToken(tokenB)
        } yield {
          r1 should be(validKey)
          r2 should be(Invalid)
          r3 should be(validKey)
          r4 should be(Invalid)
        }
        result.runSyncUnsafe()
      }
      "keep the owner of the API key" in {
        val ownedKey = Valid(ApiKeyId(nes("key-a")), "key", Some(User.Id(nes("alice"))))
        val decorator = new CacheableApiKeyServiceDecorator(mockFor(tokenA -> ownedKey))

        decorator.validateToken(tokenA).runSyncUnsafe() should be(ownedKey)
      }
    }
    "findApiKeys is called" should {
      "call the underlying service only once for the same IDs" in {
        val ids = UniqueNonEmptyList.of(ApiKeyId(nes("key-a")), ApiKeyId(nes("key-b")))
        val storedKeys = Map(ApiKeyId(nes("key-a")) -> StoredApiKey(ApiKeyId(nes("key-a")), new ju.HashMap()))
        val service = mock[ApiKeyService]
        (service
          .findApiKeys(_: UniqueNonEmptyList[ApiKeyId])(_: RequestId))
          .expects(ids, *)
          .returning(Task.now(storedKeys))
          .once()
        val decorator = new CacheableApiKeyServiceDecorator(service)

        val result = for {
          r1 <- decorator.findApiKeys(ids)
          r2 <- decorator.findApiKeys(ids)
        } yield {
          r1 should be(storedKeys)
          r2 should be(storedKeys)
        }
        result.runSyncUnsafe()
      }
    }
  }

  private def mockFor(expectations: (AuthorizationToken, ApiKeyValidationResult)*): ApiKeyService = {
    val service = mock[ApiKeyService]
    expectations.foreach { case (token, result) =>
      (service
        .validateToken(_: AuthorizationToken)(_: RequestId))
        .expects(token, *)
        .returning(Task.now(result))
        .once()
    }
    service
  }

  private lazy val validKey = Valid(ApiKeyId(nes("key-a")), "key", None)
  private lazy val tokenA = AuthorizationToken(AuthorizationTokenPrefix.NoPrefix, nes("token-a"))
  private lazy val tokenB = AuthorizationToken(AuthorizationTokenPrefix.NoPrefix, nes("token-b"))
}
