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

import org.apache.http.client.methods.HttpPost
import org.scalatest.wordspec.AnyWordSpec
import tech.beshu.ror.integration.suites.base.support.{BaseEsClusterIntegrationTest, SingleClientSupport}
import tech.beshu.ror.integration.utils.{ESVersionSupportForAnyWordSpecLike, PluginTestSupport}
import tech.beshu.ror.utils.containers.SecurityType.RorWithXpackSecurity
import tech.beshu.ror.utils.containers.images.ReadonlyRestWithEnabledXpackSecurityPlugin
import tech.beshu.ror.utils.containers.{ElasticsearchNodeDataInitializer, EsClusterContainer, EsClusterSettings}
import tech.beshu.ror.utils.elasticsearch.XpackApiManager
import tech.beshu.ror.utils.httpclient.RestClient
import tech.beshu.ror.utils.misc.CustomScalaTestMatchers

// ES checks the license before ROR sees a request to create a cross-cluster API key. Thus this suite uses a trial
// license, and the other API key tests use the basic license.
class CrossClusterApiKeySuite
    extends AnyWordSpec
    with BaseEsClusterIntegrationTest
    with PluginTestSupport
    with ESVersionSupportForAnyWordSpecLike
    with SingleClientSupport
    with CustomScalaTestMatchers {

  override implicit val rorSettingsFileName: String = "/cross_cluster_api_keys/readonlyrest.yml"

  override lazy val targetEs = container.nodes.head

  override lazy val clusterContainer: EsClusterContainer = createLocalClusterContainer(
    EsClusterSettings.create(
      clusterName = "ROR1",
      nodeDataInitializer = CrossClusterApiKeySuite.trialLicenseInitializer,
      securityType = RorWithXpackSecurity(
        ReadonlyRestWithEnabledXpackSecurityPlugin.Config.Attributes.default.copy(
          rorSettingsFileName = rorSettingsFileName
        )
      )
    )
  )

  private lazy val keyAdminXpackApiManager = new XpackApiManager(basicAuthClient("keyadmin", "test"), esVersionUsed)
  private lazy val keyUserXpackApiManager = new XpackApiManager(basicAuthClient("keyuser", "test"), esVersionUsed)

  "A cross-cluster API key" should {
    "be created by an API key admin" excludeES (allEs6x, allEs7x, allEs8xBelowEs810x) in {
      keyAdminXpackApiManager.createCrossClusterApiKey("admin-cross-cluster-key") should have statusCode 200
    }
    "not be created by a user who is not an API key admin" excludeES (allEs6x, allEs7x, allEs8xBelowEs810x) in {
      val response = keyUserXpackApiManager.createCrossClusterApiKey("user-cross-cluster-key")

      response should have statusCode 403
      response.responseJson("error")("due_to").str should be("OPERATION_NOT_ALLOWED")
    }
  }

}

object CrossClusterApiKeySuite {

  private def trialLicenseInitializer: ElasticsearchNodeDataInitializer = (_: String, adminRestClient: RestClient) => {
    val request = new HttpPost(adminRestClient.from("/_license/start_trial", Map("acknowledge" -> "true")))
    adminRestClient.handle(request) { response =>
      val statusCode = response.getStatusLine.getStatusCode
      if (statusCode != 200) throw new IllegalStateException(s"Cannot start the trial license: HTTP $statusCode")
    }
  }

}
