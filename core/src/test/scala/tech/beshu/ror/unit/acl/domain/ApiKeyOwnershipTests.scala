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
package tech.beshu.ror.unit.acl.domain

import eu.timepit.refined.types.string.NonEmptyString
import org.scalatest.matchers.should.Matchers.*
import org.scalatest.wordspec.AnyWordSpec
import tech.beshu.ror.accesscontrol.blocks.metadata.BlockMetadata
import tech.beshu.ror.accesscontrol.domain.*
import tech.beshu.ror.accesscontrol.domain.LoggedUser.{DirectlyLoggedUser, ImpersonatedUser}
import tech.beshu.ror.es.services.ApiKeyService.ApiKeyValidationResult
import tech.beshu.ror.utils.TestsUtils.nes

import java.util as ju

class ApiKeyOwnershipTests extends AnyWordSpec {

  "ApiKeyRorMetadata" when {
    "the owner is read from the metadata JSON" should {
      "give the owner" in {
        ApiKeyRorMetadata.ownerFromJson("""{"team":"a","_ror":{"owner":"alice"}}""") should be(Some(userId("alice")))
      }
      "give no owner" when {
        "the metadata has no _ror object" in {
          ApiKeyRorMetadata.ownerFromJson("""{"team":"a"}""") should be(None)
        }
        "the owner is not a string" in {
          ApiKeyRorMetadata.ownerFromJson("""{"_ror":{"owner":1}}""") should be(None)
        }
        "the owner is an empty string" in {
          ApiKeyRorMetadata.ownerFromJson("""{"_ror":{"owner":""}}""") should be(None)
        }
        "the _ror field is not an object" in {
          ApiKeyRorMetadata.ownerFromJson("""{"_ror":"alice"}""") should be(None)
        }
        "the JSON is malformed" in {
          ApiKeyRorMetadata.ownerFromJson("""{"_ror":""") should be(None)
        }
      }
    }
    "the owner is read from the metadata map" should {
      "give the owner" in {
        ApiKeyRorMetadata.ownerFrom(metadataWithOwner("alice")) should be(Some(userId("alice")))
      }
      "give no owner" when {
        "the metadata is null" in {
          ApiKeyRorMetadata.ownerFrom(null) should be(None)
        }
        "the metadata has no _ror object" in {
          ApiKeyRorMetadata.ownerFrom(metadataOf("team" -> "a")) should be(None)
        }
        "the _ror field is not a map" in {
          ApiKeyRorMetadata.ownerFrom(metadataOf("_ror" -> "alice")) should be(None)
        }
      }
    }
    "the owner is added to the metadata" should {
      "keep the client fields and leave the client map as it is" in {
        val clientMetadata = metadataOf("team" -> "a")

        val result = ApiKeyRorMetadata.withOwner(clientMetadata, userId("alice"))

        result.get("team") should be("a")
        ApiKeyRorMetadata.ownerFrom(result) should be(Some(userId("alice")))
        clientMetadata.containsKey("_ror") should be(false)
      }
      "replace a _ror object of the client" in {
        val result = ApiKeyRorMetadata.withOwner(metadataWithOwner("mallory"), userId("alice"))

        ApiKeyRorMetadata.ownerFrom(result) should be(Some(userId("alice")))
      }
      "accept null metadata" in {
        val result = ApiKeyRorMetadata.withOwner(null, userId("alice"))

        result.size() should be(1)
        ApiKeyRorMetadata.ownerFrom(result) should be(Some(userId("alice")))
      }
    }
    "the _ror object is removed from the metadata" should {
      "keep the other fields and leave the given map as it is" in {
        val metadata = metadataWithOwner("alice")
        metadata.put("env", "prod")

        val result = ApiKeyRorMetadata.withoutRorObject(metadata)

        result.containsKey("_ror") should be(false)
        result.get("env") should be("prod")
        metadata.containsKey("_ror") should be(true)
      }
      "accept null metadata" in {
        ApiKeyRorMetadata.withoutRorObject(null).isEmpty should be(true)
      }
    }
    "a stored _ror object is added to the metadata" should {
      "keep the client fields and the stored object" in {
        val storedRorObject = metadataWithOwner("alice").get("_ror")

        val result = ApiKeyRorMetadata.withRorObject(metadataOf("env" -> "prod"), storedRorObject)

        result.get("env") should be("prod")
        ApiKeyRorMetadata.ownerFrom(result) should be(Some(userId("alice")))
      }
    }
  }

  "ApiKeyValidationResult" should {
    "keep the owner from the metadata JSON" in {
      ApiKeyValidationResult.from("id-1", "key", Some("""{"_ror":{"owner":"alice"}}""")) should be(
        ApiKeyValidationResult.Valid(ApiKeyId(nes("id-1")), "key", Some(userId("alice")))
      )
    }
    "have no owner when ES gives no metadata" in {
      ApiKeyValidationResult.from("id-1", "key", None) should be(
        ApiKeyValidationResult.Valid(ApiKeyId(nes("id-1")), "key", None)
      )
    }
    "be invalid when ES gives no API key ID" in {
      ApiKeyValidationResult.from("", "key", None) should be(ApiKeyValidationResult.Invalid)
    }
  }

  "ApiKeyManagementPolicy" when {
    "it finds the caller" should {
      "give an admin" when {
        "the block sets the Kibana access admin" in {
          policy().callerFrom(withKibanaAccess(KibanaAccess.Admin)) should be(ApiKeyCaller.Admin)
        }
        "the block sets the Kibana access unrestricted" in {
          policy().callerFrom(withKibanaAccess(KibanaAccess.Unrestricted(explicit = true))) should be(
            ApiKeyCaller.Admin
          )
        }
      }
      "give a regular user" when {
        "the block sets a Kibana access other than admin and unrestricted" in {
          List(KibanaAccess.RO, KibanaAccess.ROStrict, KibanaAccess.RW, KibanaAccess.ApiOnly).foreach { access =>
            policy().callerFrom(withKibanaAccess(access)) should be(ApiKeyCaller.Regular(userId("alice")))
          }
        }
        "the block sets no Kibana access, so the Kibana policy has the default unrestricted access" in {
          policy().callerFrom(blockMetadataOf(DirectlyLoggedUser(userId("alice")))) should be(
            ApiKeyCaller.Regular(userId("alice"))
          )
          val onlyKibanaIndex =
            blockMetadataOf(DirectlyLoggedUser(userId("alice"))).withKibanaIndex(KibanaIndexName.default)
          onlyKibanaIndex.kibanaPolicy.map(_.access) should be(Some(KibanaAccess.Unrestricted(explicit = false)))
          policy().callerFrom(onlyKibanaIndex) should be(ApiKeyCaller.Regular(userId("alice")))
        }
      }
      "give an anonymous caller when no user is logged, also with the Kibana access admin" in {
        policy().callerFrom(BlockMetadata.empty) should be(ApiKeyCaller.Anonymous)
        policy().callerFrom(BlockMetadata.empty.withKibanaAccess(KibanaAccess.Admin)) should be(ApiKeyCaller.Anonymous)
      }
    }
    "it checks who can manage an API key" should {
      "let an admin manage each API key, also one with no owner" in {
        policy().mayManage(ApiKeyCaller.Admin, Some(userId("alice"))) should be(true)
        policy().mayManage(ApiKeyCaller.Admin, None) should be(true)
      }
      "let a user manage only own API keys" in {
        policy().mayManage(ApiKeyCaller.Regular(userId("alice")), Some(userId("alice"))) should be(true)
        policy().mayManage(ApiKeyCaller.Regular(userId("alice")), Some(userId("bob"))) should be(false)
        policy().mayManage(ApiKeyCaller.Regular(userId("alice")), None) should be(false)
      }
      "compare the owner with the user ID case sensitivity" in {
        policy().mayManage(ApiKeyCaller.Regular(userId("ALICE")), Some(userId("alice"))) should be(false)
        policy(CaseSensitivity.Disabled)
          .mayManage(ApiKeyCaller.Regular(userId("ALICE")), Some(userId("alice"))) should be(
          true
        )
      }
      "not let an anonymous caller manage an API key" in {
        policy().mayManage(ApiKeyCaller.Anonymous, Some(userId("alice"))) should be(false)
        policy().mayManage(ApiKeyCaller.Anonymous, None) should be(false)
      }
    }
    "it finds the owner of a new API key" should {
      "give the user who logged in directly" in {
        policy().ownerOfNewKey(blockMetadataOf(DirectlyLoggedUser(userId("alice")))) should be(
          Right(Some(userId("alice")))
        )
      }
      "give no owner when no user is logged" in {
        policy().ownerOfNewKey(BlockMetadata.empty) should be(Right(None))
      }
      "deny an impersonated user" in {
        policy()
          .ownerOfNewKey(blockMetadataOf(ImpersonatedUser(userId("alice"), userId("admin")))) shouldBe a[Left[?, ?]]
      }
      "deny a user who an API key authenticated" in {
        val metadata = blockMetadataOf(DirectlyLoggedUser(userId("alice"))).withApiKey(ApiKeyId(nes("key-1")))
        policy().ownerOfNewKey(metadata) shouldBe a[Left[?, ?]]
      }
    }
  }

  private def policy(caseSensitivity: CaseSensitivity = CaseSensitivity.Enabled) =
    new ApiKeyManagementPolicy(caseSensitivity)

  private def withKibanaAccess(access: KibanaAccess): BlockMetadata =
    blockMetadataOf(DirectlyLoggedUser(userId("alice"))).withKibanaAccess(access)

  private def blockMetadataOf(loggedUser: LoggedUser): BlockMetadata = BlockMetadata.empty.withLoggedUser(loggedUser)

  private def metadataOf(entries: (String, AnyRef)*): ju.Map[String, AnyRef] = {
    val map = new ju.LinkedHashMap[String, AnyRef]()
    entries.foreach { case (key, value) => map.put(key, value) }
    map
  }

  private def metadataWithOwner(owner: String): ju.Map[String, AnyRef] = {
    val ror = new ju.LinkedHashMap[String, AnyRef]()
    ror.put("owner", owner)
    metadataOf("_ror" -> ror)
  }

  private def userId(value: String) = User.Id(NonEmptyString.unsafeFrom(value))
}
