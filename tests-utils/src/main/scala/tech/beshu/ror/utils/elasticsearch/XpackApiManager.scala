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
package tech.beshu.ror.utils.elasticsearch

import org.apache.http.HttpResponse
import org.apache.http.client.methods.{HttpDelete, HttpGet, HttpPost, HttpPut}
import tech.beshu.ror.utils.elasticsearch.BaseManager.JSON
import tech.beshu.ror.utils.httpclient.{HttpDeleteWithEntity, HttpGetWithEntity, RestClient}
import tech.beshu.ror.utils.misc.ScalaUtils.waitForCondition
import tech.beshu.ror.utils.misc.Version

class XpackApiManager(
    client: RestClient,
    esVersion: String,
    override val additionalHeaders: Map[String, String] = Map.empty
) extends BaseManager(client, esVersion, esNativeApi = true) {

  def rollup(
      jobId: String,
      indexPattern: String,
      rollupIndex: String,
      timestampField: String = "timestamp",
      aggregableField: String = "count"
  ): JsonResponse = {
    val response =
      call(createRollupRequest(jobId, indexPattern, rollupIndex, timestampField, aggregableField), new JsonResponse(_))
    if (response.isSuccess) {
      waitForCondition(s"Job $jobId is indexed") {
        getAllRollupJobs.jobs.exists(_("config")("id").str == jobId)
      }
    }
    response
  }

  def deleteRollupJob(jobId: String): JsonResponse = {
    call(createDeleteRollupJobRequest(jobId), new JsonResponse(_))
  }

  def deleteAllRollupJobs(): Unit = {
    getAllRollupJobs.jobs match {
      case Nil  =>
      case jobs =>
        jobs.foreach { jobJson =>
          val jobId = jobJson("config")("id").str
          deleteRollupJob(jobId).force()
        }
        waitForCondition("All rollup jobs are deleted") {
          getAllRollupJobs.jobs.isEmpty
        }
    }
  }

  def getAllRollupJobs: RollupJobsResult = getRollupJobs("_all")

  def getRollupJobs(jobId: String): RollupJobsResult = {
    call(createGetRollupJobsRequest(jobId), new RollupJobsResult(_))
  }

  def getRollupJobCapabilities(indexPattern: String): RollupCapabilitiesResult = {
    call(createGetRollupJobCapabilitiesRequest(indexPattern), new RollupCapabilitiesResult(_))
  }

  def getRollupIndexCapabilities(rollupIndex: String, rollupIndices: String*): RollupCapabilitiesResult = {
    call(createGetRollupIndexCapabilitiesRequest(rollupIndex :: rollupIndices.toList), new RollupCapabilitiesResult(_))
  }

  def rollupSearch(rollupIndex: String): JsonResponse = {
    call(createRollupSearchRequest(rollupIndex), new JsonResponse(_))
  }

  def hasPrivileges(
      clusterPrivileges: Iterable[String] = List.empty,
      indexPrivileges: Iterable[JSON] = List.empty,
      applicationPrivileges: Iterable[JSON] = List.empty
  ): JsonResponse = {
    call(createHasPrivilegesRequest(clusterPrivileges, indexPrivileges, applicationPrivileges), new JsonResponse(_))
  }

  def userPrivileges(): JsonResponse = {
    call(createUserPrivilegesRequest(), new JsonResponse(_))
  }

  def grantApiKeyPrivilege(username: String, password: String): JsonResponse = {
    call(createGrantApiKeyPrivilegeRequest(username, password), new JsonResponse(_))
  }

  def getServiceAccounts(): JsonResponse = {
    call(new HttpGet(client.from("/_security/service")), new JsonResponse(_))
  }

  def getServiceAccount(namespace: String, service: String): JsonResponse = {
    call(new HttpGet(client.from(s"/_security/service/$namespace/$service")), new JsonResponse(_))
  }

  def getServiceAccountCredentials(namespace: String, service: String): JsonResponse = {
    call(new HttpGet(client.from(s"/_security/service/$namespace/$service/credential")), new JsonResponse(_))
  }

  def createServiceAccountToken(namespace: String, service: String, tokenName: String): JsonResponse = {
    call(
      new HttpPost(client.from(s"/_security/service/$namespace/$service/credential/token/$tokenName")),
      new JsonResponse(_)
    )
  }

  def deleteServiceAccountToken(namespace: String, service: String, tokenName: String): JsonResponse = {
    call(
      new HttpDelete(client.from(s"/_security/service/$namespace/$service/credential/token/$tokenName")),
      new JsonResponse(_)
    )
  }

  def createApiKey(keyName: String, metadata: Option[JSON] = None): JsonResponse = {
    call(createApiKeyRequest(keyName, metadata), new JsonResponse(_))
  }

  def createCrossClusterApiKey(keyName: String): JsonResponse = {
    call(createCrossClusterApiKeyRequest(keyName), new JsonResponse(_))
  }

  def getApiKey(keyId: String): JsonResponse = {
    call(new HttpGet(client.from("/_security/api_key", Map("id" -> keyId))), new JsonResponse(_))
  }

  def getApiKeys(params: Map[String, String] = Map.empty): JsonResponse = {
    call(new HttpGet(client.from("/_security/api_key", params)), new JsonResponse(_))
  }

  def invalidateApiKey(keyId: String): JsonResponse = {
    call(createInvalidateApiKeyRequest(ujson.Obj("ids" -> ujson.Arr(keyId))), new JsonResponse(_))
  }

  def invalidateApiKeys(body: JSON): JsonResponse = {
    call(createInvalidateApiKeyRequest(body), new JsonResponse(_))
  }

  def updateApiKey(keyId: String, roleDescriptors: Option[JSON] = None, metadata: Option[JSON] = None): JsonResponse = {
    call(createUpdateApiKeyRequest(keyId, roleDescriptors, metadata), new JsonResponse(_))
  }

  def bulkUpdateApiKeys(keyIds: String*): JsonResponse = {
    bulkUpdateApiKeysWithMetadata(keyIds, metadata = None)
  }

  def bulkUpdateApiKeysWithMetadata(keyIds: Seq[String], metadata: Option[JSON]): JsonResponse = {
    call(createBulkUpdateApiKeysRequest(keyIds, metadata), new JsonResponse(_))
  }

  def queryApiKeys(nameFilter: Option[String] = None): JsonResponse = {
    call(createQueryApiKeysRequest(nameFilter), new JsonResponse(_))
  }

  def getTerms(index: String, field: String): GetTermsResponse = {
    call(createGetTermsRequest(index, field), new GetTermsResponse(_))
  }

  private def createRollupRequest(
      jobId: String,
      indexPattern: String,
      rollupIndex: String,
      timestampField: String,
      aggregableField: String
  ) = {
    val endpoint =
      if (Version.greaterOrEqualThan(esVersion, 7, 0, 0)) s"/_rollup/job/$jobId"
      else s"/_xpack/rollup/job/$jobId"
    val request = new HttpPut(client.from(endpoint))
    request.addHeader("Content-Type", "application/json")
    request.setEntity(rollupRequestEntityString(esVersion, indexPattern, rollupIndex, timestampField, aggregableField))
    request
  }

  private def rollupRequestEntityString(
      esVersion: String,
      indexPattern: String,
      rollupIndex: String,
      timestampField: String,
      aggregableField: String
  ) = {
    if (Version.greaterOrEqualThan(esVersion, 7, 2, 0)) {
      stringEntity(
        s"""
           |{
           |  "index_pattern": "$indexPattern",
           |  "rollup_index": "$rollupIndex",
           |  "cron": "* * */2 * * ?",
           |  "page_size": 1000,
           |  "groups": {
           |    "date_histogram": {
           |      "field": "$timestampField",
           |      "fixed_interval": "1h",
           |      "delay": "7d"
           |    },
           |    "terms": {
           |       "fields": [ "$aggregableField" ]
           |     }
           |  },
           |  "metrics": [
           |    {
           |      "field": "$aggregableField",
           |      "metrics": [ "min", "max", "sum" ]
           |    }
           |  ]
           |}
      """.stripMargin
      )
    } else {
      stringEntity(
        s"""
           |{
           |  "index_pattern": "$indexPattern",
           |  "rollup_index": "$rollupIndex",
           |  "cron": "* * */2 * * ?",
           |  "page_size": 1000,
           |  "groups": {
           |    "date_histogram": {
           |      "field": "$timestampField",
           |      "interval": "1h",
           |      "delay": "7d"
           |    },
           |    "terms": {
           |       "fields": [ "$aggregableField" ]
           |     }
           |  },
           |  "metrics": [
           |    {
           |      "field": "$aggregableField",
           |      "metrics": [ "min", "max", "sum" ]
           |    }
           |  ]
           |}
      """.stripMargin
      )
    }
  }

  private def createDeleteRollupJobRequest(jobId: String) = {
    val endpoint =
      if (Version.greaterOrEqualThan(esVersion, 7, 0, 0)) s"/_rollup/job/$jobId"
      else s"/_xpack/rollup/job/$jobId"
    new HttpDelete(client.from(endpoint))
  }

  private def createGetRollupJobsRequest(jobId: String) = {
    val endpoint =
      if (Version.greaterOrEqualThan(esVersion, 7, 0, 0)) s"/_rollup/job/$jobId"
      else s"/_xpack/rollup/job/$jobId"
    new HttpGet(client.from(endpoint))
  }

  private def createGetRollupJobCapabilitiesRequest(index: String) = {
    val endpoint =
      if (Version.greaterOrEqualThan(esVersion, 7, 0, 0)) s"/_rollup/data/$index"
      else s"/_xpack/rollup/data/$index"
    new HttpGet(client.from(endpoint))
  }

  private def createGetRollupIndexCapabilitiesRequest(indices: List[String]) = {
    val endpoint =
      if (Version.greaterOrEqualThan(esVersion, 7, 0, 0)) s"/${indices.mkString(",")}/_rollup/data"
      else s"/${indices.mkString(",")}/_xpack/rollup/data"
    new HttpGet(client.from(endpoint))
  }

  private def createRollupSearchRequest(rollupIndex: String) = {
    val request = new HttpGetWithEntity(client.from(s"/$rollupIndex/_rollup_search"))
    request.setHeader("Content-Type", "application/json")
    request.setEntity(
      stringEntity(
        s"""
           |{
           |  "size": 0,
           |  "aggregations": {
           |    "max_count": {
           |      "max": {
           |        "field": "count"
           |      }
           |    }
           |  }
           |}
       """.stripMargin
      )
    )
    request
  }

  private def createHasPrivilegesRequest(
      clusterPrivileges: Iterable[String],
      indexPrivileges: Iterable[JSON],
      applicationPrivileges: Iterable[JSON]
  ) = {
    val request = new HttpGetWithEntity(client.from("/_security/user/_has_privileges"))
    request.setHeader("Content-Type", "application/json")
    request.setEntity(
      stringEntity(
        s"""
           |{
           |  "cluster": [ ${clusterPrivileges.map(p => s"\"$p\"").mkString(",")} ],
           |  "index": [ ${indexPrivileges.map(ujson.write(_)).mkString(",")} ],
           |  "application": [ ${applicationPrivileges.map(ujson.write(_)).mkString(",")} ]
           |}
       """.stripMargin
      )
    )
    request
  }

  private def createUserPrivilegesRequest() = {
    new HttpGet(client.from("/_security/user/_privileges"))
  }

  private def createGrantApiKeyPrivilegeRequest(username: String, password: String) = {
    val request = new HttpPost(client.from("/_security/api_key/grant"))
    request.setHeader("Content-Type", "application/json")
    request.setEntity(
      stringEntity(
        s"""{
           |  "grant_type": "password",
           |  "username": "$username",
           |  "password": "$password",
           |  "api_key": {"name": "granted-api-key","expiration": "1d"}
           |}""".stripMargin
      )
    )
    request
  }

  private def createApiKeyRequest(keyName: String, metadata: Option[JSON]) = {
    val request = new HttpPost(client.from("/_security/api_key"))
    request.setHeader("Content-Type", "application/json")
    val body = ujson.Obj("name" -> keyName, "expiration" -> "1d", "role_descriptors" -> ujson.Obj())
    metadata.foreach(m => body("metadata") = m)
    request.setEntity(stringEntity(ujson.write(body)))
    request
  }

  private def createCrossClusterApiKeyRequest(keyName: String) = {
    val request = new HttpPost(client.from("/_security/cross_cluster/api_key"))
    request.setHeader("Content-Type", "application/json")
    val body = ujson.Obj(
      "name" -> keyName,
      "expiration" -> "1d",
      "access" -> ujson.Obj("search" -> ujson.Arr(ujson.Obj("names" -> ujson.Arr("*"))))
    )
    request.setEntity(stringEntity(ujson.write(body)))
    request
  }

  private def createInvalidateApiKeyRequest(body: JSON) = {
    val request = new HttpDeleteWithEntity(client.from("/_security/api_key"))
    request.setHeader("Content-Type", "application/json")
    request.setEntity(stringEntity(ujson.write(body)))
    request
  }

  private def createUpdateApiKeyRequest(keyId: String, roleDescriptors: Option[JSON], metadata: Option[JSON]) = {
    val request = new HttpPut(client.from(s"/_security/api_key/$keyId"))
    request.setHeader("Content-Type", "application/json")
    val body = ujson.Obj()
    roleDescriptors.foreach(rd => body("role_descriptors") = rd)
    metadata.foreach(m => body("metadata") = m)
    request.setEntity(stringEntity(ujson.write(body)))
    request
  }

  private def createBulkUpdateApiKeysRequest(keyIds: Seq[String], metadata: Option[JSON]) = {
    val request = new HttpPost(client.from("/_security/api_key/_bulk_update"))
    request.setHeader("Content-Type", "application/json")
    val body = ujson.Obj("ids" -> ujson.Arr.from(keyIds))
    metadata.foreach(m => body("metadata") = m)
    request.setEntity(stringEntity(ujson.write(body)))
    request
  }

  private def createQueryApiKeysRequest(nameFilter: Option[String]) = {
    val request = new HttpPost(client.from("/_security/_query/api_key"))
    request.setHeader("Content-Type", "application/json")
    val body = nameFilter match {
      case Some(name) => s"""{"query": {"term": {"name": "$name"}}}"""
      case None       => "{}"
    }
    request.setEntity(stringEntity(body))
    request
  }

  // The ES default `timeout` is 1 s, and ES counts the time from the arrival of the request, so the
  // time ROR takes counts too. On a busy CI runner ES then returns 200 with no terms and
  // "complete": false. GetTermsResponse fails on such a response. ES accepts at most 1 minute.
  private def createGetTermsRequest(index: String, field: String) = {
    val request = new HttpPost(client.from(s"/$index/_terms_enum"))
    request.setHeader("Content-Type", "application/json")
    request.setEntity(
      stringEntity(
        s"""{
           |  "field": "$field",
           |  "timeout": "30s"
           |}""".stripMargin
      )
    )
    request
  }

  class RollupJobsResult(response: HttpResponse) extends JsonResponse(response) {
    lazy val jobs: List[JSON] = responseJson("jobs").arr.toList
  }

  class RollupCapabilitiesResult(response: HttpResponse) extends JsonResponse(response) {

    lazy val capabilities: Map[String, List[JSON]] = {
      responseJson.obj.toMap.view.mapValues(_("rollup_jobs").arr.toList).toMap
    }

  }

  class GetTermsResponse(response: HttpResponse) extends JsonResponse(response) {

    lazy val terms: Set[String] = {
      if (responseJson.obj.get("complete").exists(_.boolOpt.contains(false))) {
        throw new IllegalStateException(
          s"ES returned an incomplete _terms_enum result (\"complete\": false). Response: $body"
        )
      }
      responseJson.obj("terms").arr.map(_.str).toSet
    }

  }

}
