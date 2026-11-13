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
package tech.beshu.ror.integration.suites

import tech.beshu.ror.integration.suites.base.BaseXpackApiSuite
import tech.beshu.ror.integration.utils.SingletonLdapContainers
import tech.beshu.ror.utils.TestUjson.ujson
import tech.beshu.ror.utils.containers.dependencies.ldap
import tech.beshu.ror.utils.containers.images.ReadonlyRestWithEnabledXpackSecurityPlugin
import tech.beshu.ror.utils.containers.images.domain.Enabled
import tech.beshu.ror.utils.containers.{DependencyDef, ElasticsearchNodeDataInitializer, SecurityType}
import tech.beshu.ror.utils.elasticsearch.BaseManager.JSON
import tech.beshu.ror.utils.elasticsearch.{
  BaseManager,
  DocumentManager,
  IndexManager,
  RorApiManager,
  SearchManager,
  XpackApiManager
}
import tech.beshu.ror.utils.httpclient.RestClient
import tech.beshu.ror.utils.misc.Resources.getResourceContent
import tech.beshu.ror.utils.misc.Version

import java.nio.charset.StandardCharsets.UTF_8
import java.util.Base64

class XpackApiWithRorWithEnabledXpackSecuritySuite extends BaseXpackApiSuite {

  override implicit lazy val rorSettingsFileName: String =
    if (Version.greaterOrEqualThan(esVersionUsed, 7, 14, 0)) "/xpack_api/readonlyrest_without_ror_ssl_es714+.yml"
    else "/xpack_api/readonlyrest_without_ror_ssl.yml"

  override protected def rorClusterSecurityType: SecurityType =
    SecurityType.RorWithXpackSecurity(
      ReadonlyRestWithEnabledXpackSecurityPlugin.Config.Attributes.default.copy(
        rorSettingsFileName = rorSettingsFileName,
        restSsl = Enabled.Yes(ReadonlyRestWithEnabledXpackSecurityPlugin.Config.RestSsl.Xpack),
        internodeSsl = Enabled.Yes(ReadonlyRestWithEnabledXpackSecurityPlugin.Config.InternodeSsl.Xpack)
      )
    )

  override protected def clusterDependencies: List[DependencyDef] =
    if (Version.greaterOrEqualThan(esVersionUsed, 7, 14, 0)) List(ldap(name = "LDAP1", SingletonLdapContainers.ldap1))
    else Nil

  override protected def implementationSpecificInitializer(): ElasticsearchNodeDataInitializer = {
    (esVersion: String, adminRestClient: RestClient) =>
      {
        val documentManager = new DocumentManager(adminRestClient, esVersion)
        documentManager.createDoc(".apm-agent-configuration", 1, ujson.read("""{}""")).force()
        documentManager.createDoc(".fleet-servers", 1, ujson.read("""{}""")).force()
        documentManager.createDoc("api_key_group1_index", 1, ujson.read("""{"name": "group1"}""")).force()
      }
  }

  private lazy val cartmanXpackApiManager = new XpackApiManager(basicAuthClient("cartman", "user2"), esVersionUsed)
  private lazy val morganXpackApiManager = new XpackApiManager(basicAuthClient("morgan", "user1"), esVersionUsed)
  private lazy val localKeyUserXpackApiManager =
    new XpackApiManager(basicAuthClient("localkeyuser", "test"), esVersionUsed)
  private lazy val keyAdminXpackApiManager = new XpackApiManager(basicAuthClient("keyadmin", "test"), esVersionUsed)

  private final case class CreatedApiKey(id: String, encoded: String)

  private def createApiKey(manager: XpackApiManager, name: String, metadata: Option[JSON] = None): CreatedApiKey = {
    val response = manager.createApiKey(name, metadata)
    response should have statusCode 200
    val id = response.responseJson("id").str
    val value = response.responseJson("api_key").str
    CreatedApiKey(id, Base64.getEncoder.encodeToString(s"$id:$value".getBytes(UTF_8)))
  }

  private def apiKeySearchManager(apiKey: CreatedApiKey) =
    new SearchManager(tokenAuthClient(s"ApiKey ${apiKey.encoded}"), esVersionUsed)

  private def apiKeyMetadata(manager: XpackApiManager, id: String): JSON = {
    val response = manager.getApiKey(id)
    response should have statusCode 200
    response.responseJson("api_keys")(0)("metadata")
  }

  private def apiKeyIdsIn(response: BaseManager#JsonResponse): List[String] =
    response.responseJson("api_keys").arr.map(_("id").str).toList

  private def loadTestSettings(): Unit = {
    new RorApiManager(adminClient, esVersionUsed)
      .updateRorTestSettings(clusterContainer.resolvedRorSettings(getResourceContent(rorSettingsFileName)))
      .forceOkStatus()
  }

  "Security API" when {
    "/_security/user/_has_privileges endpoint is called" should {
      "return ROR artificial user" excludeES allEs6x in {
        val response = adminXpackApiManager.hasPrivileges(
          clusterPrivileges = "monitor" :: Nil,
          applicationPrivileges = ujson.read(
            s"""
               |{
               |  "application": "kibana",
               |  "resources":["space:default"],
               |  "privileges":["version:$esVersionUsed","login:"]
               |}
               |""".stripMargin
          ) :: Nil,
          indexPrivileges = ujson.read(
            s"""
               |{
               |  "names": [".monitoring-*-6-*,.monitoring-*-7-*"],
               |  "privileges":["read"]
               |}
               |""".stripMargin
          ) :: Nil
        )

        response should have statusCode 200
        response.responseJson should be(
          ujson.read(
            s"""
               |{
               |  "username":"_xpack",
               |  "has_all_requested":true,
               |  "cluster":{
               |    "monitor":true
               |  },
               |  "index":{
               |    ".monitoring-*-6-*,.monitoring-*-7-*":{
               |      "read":true
               |    }
               |  },
               |  "application":{
               |    "kibana":{
               |      "space:default":{
               |        "login:":true,
               |        "version:$esVersionUsed":true
               |      }
               |    }
               |  }
               |}
               |""".stripMargin
          )
        )
      }
    }
    "/_security/user/_privileges endpoint is called" should {
      "return ROR artificial user's privileges" excludeES allEs6x in {
        val response = adminXpackApiManager.userPrivileges()
        response should have statusCode 200
        if (Version.greaterOrEqualThan(esVersionUsed, 8, 3, 0)) {
          response.responseJson should be(
            ujson.read(
              s"""
                 |{
                 |  "cluster":["all"],
                 |  "global":[],
                 |  "indices":[
                 |    {
                 |      "names":["*"],
                 |      "privileges":["all"],
                 |      "allow_restricted_indices":false
                 |    }
                 |  ],
                 |  "applications":[],
                 |  "run_as":[]
                 |}
                 |""".stripMargin
            )
          )
        } else {
          response.responseJson should be(
            ujson.read(
              s"""
                 |{
                 |  "cluster":["all"],
                 |  "global":[],
                 |  "indices":[
                 |    {
                 |      "names":["*"],
                 |      "privileges":["all"],
                 |      "allow_restricted_indices":false
                 |    }
                 |  ],
                 |  "applications":[
                 |    {
                 |      "application":"*",
                 |      "privileges":["*"],
                 |      "resources":["*"]
                 |    }
                 |  ],
                 |  "run_as":[]
                 |}
                 |""".stripMargin
            )
          )
        }
      }
    }
    "/_security/api_key endpoints are called" should {
      "allow granting an API key" excludeES (allEs6x, allEs7xBelowEs714x) in {
        val response = adminXpackApiManager.grantApiKeyPrivilege("admin", "admin")
        response should have statusCode 200
      }
      "allow getting an API key by id" excludeES (allEs6x, allEs7xBelowEs714x) in {
        val createResponse = adminXpackApiManager.createApiKey("test-get-key")
        createResponse should have statusCode 200
        val apiKeyId = createResponse.responseJson("id").str

        val getResponse = adminXpackApiManager.getApiKey(apiKeyId)
        getResponse should have statusCode 200
        getResponse.responseJson("api_keys").arr.size should be(1)
        getResponse.responseJson("api_keys")(0)("id").str should be(apiKeyId)
        getResponse.responseJson("api_keys")(0)("name").str should be("test-get-key")
      }
      "allow creating and using an API key" excludeES (allEs6x, allEs7xBelowEs714x) in {
        val createResponse = adminXpackApiManager.createApiKey("test-agent-key")
        createResponse should have statusCode 200
        createResponse.responseJson("name").str should be("test-agent-key")

        val apiKeyId = createResponse.responseJson("id").str
        val apiKeyValue = createResponse.responseJson("api_key").str
        val encodedKey = Base64.getEncoder.encodeToString(s"$apiKeyId:$apiKeyValue".getBytes(UTF_8))

        val agentSearchManager = new SearchManager(tokenAuthClient(s"ApiKey $encodedKey"), esVersionUsed)
        val searchResponse = agentSearchManager.search(".apm-agent-configuration")
        searchResponse should have statusCode 200

        val invalidateResponse = adminXpackApiManager.invalidateApiKey(apiKeyId)
        invalidateResponse should have statusCode 200

        val searchAfterInvalidateResponse = agentSearchManager.search(".apm-agent-configuration")
        searchAfterInvalidateResponse should have statusCode 403
      }
      "allow updating an API key" excludeES (allEs6x, allEs7x, allEs8xBelowEs84x) in {
        val createResponse = adminXpackApiManager.createApiKey("test-update-key")
        createResponse should have statusCode 200
        val apiKeyId = createResponse.responseJson("id").str
        val apiKeyValue = createResponse.responseJson("api_key").str
        val encodedKey = Base64.getEncoder.encodeToString(s"$apiKeyId:$apiKeyValue".getBytes(UTF_8))

        val updateResponse = adminXpackApiManager.updateApiKey(apiKeyId)
        updateResponse should have statusCode 200

        val agentSearchManager = new SearchManager(tokenAuthClient(s"ApiKey $encodedKey"), esVersionUsed)
        agentSearchManager.search(".apm-agent-configuration") should have statusCode 200
      }
      "allow bulk updating API keys" excludeES (allEs6x, allEs7x, allEs8xBelowEs85x) in {
        val createResponse1 = adminXpackApiManager.createApiKey("test-bulk-update-key-1")
        createResponse1 should have statusCode 200
        val createResponse2 = adminXpackApiManager.createApiKey("test-bulk-update-key-2")
        createResponse2 should have statusCode 200
        val keyId1 = createResponse1.responseJson("id").str
        val keyId2 = createResponse2.responseJson("id").str
        val keyValue1 = createResponse1.responseJson("api_key").str
        val encodedKey1 = Base64.getEncoder.encodeToString(s"$keyId1:$keyValue1".getBytes(UTF_8))

        val bulkUpdateResponse = adminXpackApiManager.bulkUpdateApiKeys(keyId1, keyId2)
        bulkUpdateResponse should have statusCode 200

        val agentSearchManager = new SearchManager(tokenAuthClient(s"ApiKey $encodedKey1"), esVersionUsed)
        agentSearchManager.search(".apm-agent-configuration") should have statusCode 200
      }
      "allow querying API keys" excludeES (allEs6x, allEs7xBelowEs715x) in {
        val keyName = "test-query-key"
        val createResponse = adminXpackApiManager.createApiKey(keyName)
        createResponse should have statusCode 200

        val queryResponse = adminXpackApiManager.queryApiKeys(Some(keyName))
        queryResponse should have statusCode 200
        queryResponse.responseJson("api_keys").arr.map(_("name").str).toList should contain(keyName)
      }
    }
    "personal API keys are used" should {
      "keep the owner and the client metadata of a new API key" excludeES (allEs6x, allEs7xBelowEs714x) in {
        val apiKey = createApiKey(cartmanXpackApiManager, "cartman-owner-key", Some(ujson.Obj("team" -> "south-park")))

        val metadata = apiKeyMetadata(cartmanXpackApiManager, apiKey.id)
        metadata("_ror")("owner").str should be("cartman")
        metadata("team").str should be("south-park")
      }
      "authorize a request with an API key as the owner of the API key" excludeES (allEs6x, allEs7xBelowEs714x) in {
        val cartmanKey = createApiKey(cartmanXpackApiManager, "cartman-group1-key")
        val morganKey = createApiKey(morganXpackApiManager, "morgan-group1-key")

        apiKeySearchManager(cartmanKey).search("api_key_group1_index") should have statusCode 200
        // ROR hides an index that the user cannot access
        apiKeySearchManager(morganKey).search("api_key_group1_index") should have statusCode 404
      }
      "reject client metadata that sets the owner" excludeES (allEs6x, allEs7xBelowEs714x) in {
        val response = cartmanXpackApiManager.createApiKey(
          "forged-owner-key",
          Some(ujson.Obj("_ror" -> ujson.Obj("owner" -> "morgan")))
        )
        response should have statusCode 400
      }
      "not let a request with an API key create an API key" excludeES (allEs6x, allEs7xBelowEs714x) in {
        val apiKey = createApiKey(cartmanXpackApiManager, "cartman-creator-key")
        val apiKeyXpackApiManager = new XpackApiManager(tokenAuthClient(s"ApiKey ${apiKey.encoded}"), esVersionUsed)

        val getResponse = apiKeyXpackApiManager.getApiKey(apiKey.id)
        getResponse should have statusCode 200
        getResponse.responseJson("api_keys").arr.map(_("id").str).toList should be(List(apiKey.id))

        apiKeyXpackApiManager.createApiKey("key-from-key") should have statusCode 403
      }
      "not let an impersonated user create an API key" excludeES (allEs6x, allEs7xBelowEs714x) in {
        localKeyUserXpackApiManager.createApiKey("local-user-key") should have statusCode 200

        loadTestSettings()
        val impersonatingXpackApiManager = new XpackApiManager(
          basicAuthClient("impersonator", "test"),
          esVersionUsed,
          additionalHeaders = Map("x-ror-impersonating" -> "localkeyuser")
        )
        impersonatingXpackApiManager.getApiKeys() should have statusCode 200
        impersonatingXpackApiManager.createApiKey("impersonated-key") should have statusCode 403
      }
      "stop a revoked API key at once" excludeES (allEs6x, allEs7xBelowEs714x) in {
        val apiKey = createApiKey(cartmanXpackApiManager, "cartman-revoked-key")
        val searchManager = apiKeySearchManager(apiKey)
        searchManager.search("api_key_group1_index") should have statusCode 200

        cartmanXpackApiManager.invalidateApiKey(apiKey.id) should have statusCode 200

        searchManager.search("api_key_group1_index") should have statusCode 403
      }
      "not show the API keys of another user" excludeES (allEs6x, allEs7xBelowEs714x) in {
        val apiKey = createApiKey(cartmanXpackApiManager, "cartman-hidden-key")

        val cartmanKeys = cartmanXpackApiManager.getApiKeys()
        cartmanKeys should have statusCode 200
        apiKeyIdsIn(cartmanKeys) should contain(apiKey.id)
        cartmanKeys.responseJson("api_keys").arr.map(_("metadata")("_ror")("owner").str).toSet should be(Set("cartman"))

        val morganKeys = morganXpackApiManager.getApiKeys()
        morganKeys should have statusCode 200
        apiKeyIdsIn(morganKeys) should not contain apiKey.id

        // ES answers 404 when it finds no API key with the requested ID
        val morganKeysById = morganXpackApiManager.getApiKey(apiKey.id)
        morganKeysById should have statusCode 404
        apiKeyIdsIn(morganKeysById) should be(empty)

        val morganKeysByOwnerFlag = morganXpackApiManager.getApiKeys(Map("owner" -> "true"))
        morganKeysByOwnerFlag should have statusCode 200
        apiKeyIdsIn(morganKeysByOwnerFlag) should not contain apiKey.id
      }
      "not show the API keys of another user in a query" excludeES (allEs6x, allEs7xBelowEs715x) in {
        val apiKey = createApiKey(cartmanXpackApiManager, "cartman-query-key")

        val cartmanQuery = cartmanXpackApiManager.queryApiKeys(Some("cartman-query-key"))
        cartmanQuery should have statusCode 200
        apiKeyIdsIn(cartmanQuery) should be(List(apiKey.id))

        val morganQuery = morganXpackApiManager.queryApiKeys(Some("cartman-query-key"))
        morganQuery should have statusCode 200
        apiKeyIdsIn(morganQuery) should be(empty)

        val morganQueryAll = morganXpackApiManager.queryApiKeys()
        morganQueryAll should have statusCode 200
        apiKeyIdsIn(morganQueryAll) should not contain apiKey.id
      }
      "not let a user invalidate the API key of another user" excludeES (allEs6x, allEs7xBelowEs714x) in {
        val apiKey = createApiKey(cartmanXpackApiManager, "cartman-protected-key")

        morganXpackApiManager.invalidateApiKey(apiKey.id) should have statusCode 403
        morganXpackApiManager.invalidateApiKeys(ujson.Obj("owner" -> true)) should have statusCode 403
        morganXpackApiManager.invalidateApiKeys(ujson.Obj("name" -> "cartman-protected-key")) should have statusCode 403

        apiKeySearchManager(apiKey).search("api_key_group1_index") should have statusCode 200
      }
      "let a user invalidate an API key ID that does not exist" excludeES (allEs6x, allEs7xBelowEs714x) in {
        val response = morganXpackApiManager.invalidateApiKey("unknown-api-key-id")

        response should have statusCode 200
        response.responseJson("invalidated_api_keys").arr should be(empty)
      }
      "let a user invalidate own API keys by IDs with the owner flag" excludeES (allEs6x, allEs7xBelowEs714x) in {
        val apiKey = createApiKey(cartmanXpackApiManager, "cartman-owner-flag-key")

        val response = cartmanXpackApiManager.invalidateApiKeys(
          ujson.Obj("ids" -> ujson.Arr(apiKey.id), "owner" -> true)
        )
        response should have statusCode 200
        response.responseJson("invalidated_api_keys").arr.map(_.str).toList should be(List(apiKey.id))

        apiKeySearchManager(apiKey).search("api_key_group1_index") should have statusCode 403
      }
      "not let a user invalidate the API key of another user by IDs with the owner flag" excludeES (
        allEs6x,
        allEs7xBelowEs714x
      ) in {
        val apiKey = createApiKey(cartmanXpackApiManager, "cartman-owner-flag-protected-key")

        morganXpackApiManager.invalidateApiKeys(
          ujson.Obj("ids" -> ujson.Arr(apiKey.id), "owner" -> true)
        ) should have statusCode 403

        apiKeySearchManager(apiKey).search("api_key_group1_index") should have statusCode 200
      }
      "let an admin see and invalidate the API keys of all users" excludeES (allEs6x, allEs7xBelowEs714x) in {
        val apiKey = createApiKey(cartmanXpackApiManager, "cartman-admin-key")

        val adminKeys = keyAdminXpackApiManager.getApiKeys()
        adminKeys should have statusCode 200
        apiKeyIdsIn(adminKeys) should contain(apiKey.id)

        keyAdminXpackApiManager.invalidateApiKey(apiKey.id) should have statusCode 200
        apiKeySearchManager(apiKey).search("api_key_group1_index") should have statusCode 403
      }
      "let a user with the unrestricted Kibana access see and invalidate the API keys of all users" excludeES (
        allEs6x,
        allEs7xBelowEs714x
      ) in {
        val unrestrictedXpackApiManager =
          new XpackApiManager(basicAuthClient("unrestrictedkeyadmin", "test"), esVersionUsed)
        val apiKey = createApiKey(cartmanXpackApiManager, "cartman-unrestricted-admin-key")

        apiKeyIdsIn(unrestrictedXpackApiManager.getApiKeys()) should contain(apiKey.id)
        unrestrictedXpackApiManager.invalidateApiKey(apiKey.id) should have statusCode 200
        apiKeySearchManager(apiKey).search("api_key_group1_index") should have statusCode 403
      }
      "let an admin query the API keys of all users" excludeES (allEs6x, allEs7xBelowEs715x) in {
        val apiKey = createApiKey(cartmanXpackApiManager, "cartman-admin-query-key")

        val adminQuery = keyAdminXpackApiManager.queryApiKeys(Some("cartman-admin-query-key"))
        adminQuery should have statusCode 200
        apiKeyIdsIn(adminQuery) should be(List(apiKey.id))
      }
      "keep the owner when the owner updates the metadata" excludeES (allEs6x, allEs7x, allEs8xBelowEs84x) in {
        val apiKey = createApiKey(cartmanXpackApiManager, "cartman-updated-key")

        cartmanXpackApiManager.updateApiKey(
          apiKey.id,
          metadata = Some(ujson.Obj("env" -> "prod"))
        ) should have statusCode 200

        val metadata = apiKeyMetadata(cartmanXpackApiManager, apiKey.id)
        metadata("_ror")("owner").str should be("cartman")
        metadata("env").str should be("prod")
        apiKeySearchManager(apiKey).search("api_key_group1_index") should have statusCode 200
      }
      "not let a user update the API key of another user" excludeES (allEs6x, allEs7x, allEs8xBelowEs84x) in {
        val apiKey = createApiKey(cartmanXpackApiManager, "cartman-not-for-morgan-key")

        morganXpackApiManager.updateApiKey(
          apiKey.id,
          metadata = Some(ujson.Obj("env" -> "dev"))
        ) should have statusCode 403
      }
      "keep the owner when an admin updates the metadata" excludeES (allEs6x, allEs7x, allEs8xBelowEs84x) in {
        val apiKey = createApiKey(cartmanXpackApiManager, "cartman-admin-updated-key")

        keyAdminXpackApiManager.updateApiKey(
          apiKey.id,
          metadata = Some(ujson.Obj("env" -> "qa"))
        ) should have statusCode 200

        val metadata = apiKeyMetadata(keyAdminXpackApiManager, apiKey.id)
        metadata("_ror")("owner").str should be("cartman")
        metadata("env").str should be("qa")
      }
      "accept an update with the metadata that ES gave, with the _ror object" excludeES (
        allEs6x,
        allEs7x,
        allEs8xBelowEs84x
      ) in {
        val apiKey = createApiKey(cartmanXpackApiManager, "cartman-round-trip-key")
        val fetchedMetadata = apiKeyMetadata(cartmanXpackApiManager, apiKey.id)
        fetchedMetadata("env") = "prod"

        cartmanXpackApiManager.updateApiKey(apiKey.id, metadata = Some(fetchedMetadata)) should have statusCode 200

        val metadata = apiKeyMetadata(cartmanXpackApiManager, apiKey.id)
        metadata("_ror")("owner").str should be("cartman")
        metadata("env").str should be("prod")
      }
      "keep the stored owner when an update sends another owner" excludeES (allEs6x, allEs7x, allEs8xBelowEs84x) in {
        val apiKey = createApiKey(cartmanXpackApiManager, "cartman-forged-update-key")

        cartmanXpackApiManager.updateApiKey(
          apiKey.id,
          metadata = Some(ujson.Obj("_ror" -> ujson.Obj("owner" -> "morgan"), "env" -> "prod"))
        ) should have statusCode 200

        val metadata = apiKeyMetadata(cartmanXpackApiManager, apiKey.id)
        metadata("_ror")("owner").str should be("cartman")
        metadata("env").str should be("prod")
        apiKeySearchManager(apiKey).search("api_key_group1_index") should have statusCode 200
      }
      "not let an update give an owner to an API key that has no owner" excludeES (
        allEs6x,
        allEs7x,
        allEs8xBelowEs84x
      ) in {
        val noUserXpackApiManager = new XpackApiManager(authHeader("x-no-user-api-key", "true"), esVersionUsed)
        val apiKey = createApiKey(noUserXpackApiManager, "no-owner-key")
        apiKeyMetadata(keyAdminXpackApiManager, apiKey.id).obj.contains("_ror") should be(false)

        keyAdminXpackApiManager.updateApiKey(
          apiKey.id,
          metadata = Some(ujson.Obj("_ror" -> ujson.Obj("owner" -> "cartman"), "env" -> "prod"))
        ) should have statusCode 200

        val metadata = apiKeyMetadata(keyAdminXpackApiManager, apiKey.id)
        metadata.obj.contains("_ror") should be(false)
        metadata("env").str should be("prod")
        // The "API key of a group1 user" block needs an owner. Thus no block allows this search.
        apiKeySearchManager(apiKey).search("api_key_group1_index").isSuccess should be(false)
      }
      "accept a bulk update with the metadata that ES gave, with the _ror object" excludeES (
        allEs6x,
        allEs7x,
        allEs8xBelowEs85x
      ) in {
        val apiKey = createApiKey(cartmanXpackApiManager, "cartman-bulk-round-trip-key")
        val fetchedMetadata = apiKeyMetadata(cartmanXpackApiManager, apiKey.id)
        fetchedMetadata("env") = "prod"

        cartmanXpackApiManager
          .bulkUpdateApiKeysWithMetadata(Seq(apiKey.id), Some(fetchedMetadata)) should have statusCode 200

        val metadata = apiKeyMetadata(cartmanXpackApiManager, apiKey.id)
        metadata("_ror")("owner").str should be("cartman")
        metadata("env").str should be("prod")
      }
      "not let one bulk update set the metadata of API keys of different owners" excludeES (
        allEs6x,
        allEs7x,
        allEs8xBelowEs85x
      ) in {
        val cartmanKey = createApiKey(cartmanXpackApiManager, "cartman-bulk-key")
        val morganKey = createApiKey(morganXpackApiManager, "morgan-bulk-key")

        keyAdminXpackApiManager
          .bulkUpdateApiKeysWithMetadata(
            Seq(cartmanKey.id, morganKey.id),
            Some(ujson.Obj("env" -> "qa"))
          ) should have statusCode 403
        keyAdminXpackApiManager.bulkUpdateApiKeys(cartmanKey.id, morganKey.id) should have statusCode 200
      }
    }
    "/_security/service endpoints are called" should {
      "return service accounts list" excludeES (allEs6x, allEs7xBelowEs714x) in {
        val response = adminXpackApiManager.getServiceAccounts()
        response should have statusCode 200
        response.responseJson.obj.keys should contain("elastic/fleet-server")
      }
      "return the service account" excludeES (allEs6x, allEs7xBelowEs714x) in {
        val response = adminXpackApiManager.getServiceAccount("elastic", "fleet-server")
        response should have statusCode 200
        response.responseJson.obj.keys should contain("elastic/fleet-server")
      }
      "return service account credentials" excludeES (allEs6x, allEs7xBelowEs714x) in {
        val response = adminXpackApiManager.getServiceAccountCredentials("elastic", "fleet-server")
        response should have statusCode 200
        response.responseJson("service_account").str should be("elastic/fleet-server")
      }
      "allow creating and deleting a service account token" excludeES (allEs6x, allEs7xBelowEs714x) in {
        val createResponse = adminXpackApiManager.createServiceAccountToken("elastic", "fleet-server", "test-token")
        createResponse should have statusCode 200
        createResponse.responseJson("created").bool should be(true)
        createResponse.responseJson("token")("name").str should be("test-token")

        val tokenValue = createResponse.responseJson("token")("value").str
        val fleetSearchManager = new SearchManager(tokenAuthClient(s"Bearer $tokenValue"), esVersionUsed)
        val searchResponse = fleetSearchManager.search(".fleet-servers")
        searchResponse should have statusCode 200

        val deleteResponse = adminXpackApiManager.deleteServiceAccountToken("elastic", "fleet-server", "test-token")
        deleteResponse should have statusCode 200
        deleteResponse.responseJson("found").bool should be(true)

        val searchAfterDeleteResponse = fleetSearchManager.search(".fleet-servers")
        searchAfterDeleteResponse should have statusCode 403
      }
    }
  }

  "Search API" when {
    "request with remote indices pattern and local indices pattern is called" should {
      "return indices successfully (no remote indices) when there are no remote clusters configured" excludeES allEs6x in {
        val adminIndexManager = new IndexManager(adminClient, esVersionUsed)
        val result = adminIndexManager.getIndex("*", "*:*")
        result should have statusCode 200
        result.indicesAndAliases shouldNot be(Map.empty)
      }
    }
    "request with only remote indices pattern is called" should {
      "return no indices when there are no remote clusters configured" excludeES allEs6x in {
        val adminIndexManager = new IndexManager(adminClient, esVersionUsed)
        val result = adminIndexManager.getIndex("*:*")
        result should have statusCode 200
        result.indicesAndAliases should be(Map.empty)
      }
    }
  }

}
