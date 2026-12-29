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

import cats.data.NonEmptyList
import com.nimbusds.jose.JWSAlgorithm
import org.scalatest.wordspec.AnyWordSpec
import tech.beshu.ror.integration.suites.base.support.BaseSingleNodeEsClusterTest
import tech.beshu.ror.integration.utils.{ESVersionSupportForAnyWordSpecLike, SingletonPluginTestSupport}
import tech.beshu.ror.utils.containers.DependencyDef
import tech.beshu.ror.utils.containers.dependencies.wiremock
import tech.beshu.ror.utils.elasticsearch.CatManager
import tech.beshu.ror.utils.misc.JwtUtils.*
import tech.beshu.ror.utils.misc.{CustomScalaTestMatchers, Random}

import scala.jdk.CollectionConverters.*
import scala.language.implicitConversions

//TODO change test names. Current names are copies from old java integration tests
class JwtAuthSuite
    extends AnyWordSpec
    with BaseSingleNodeEsClusterTest
    with SingletonPluginTestSupport
    with ESVersionSupportForAnyWordSpecLike
    with CustomScalaTestMatchers {

  private val algo = JWSAlgorithm.HS256
  private val validKey =
    "123456.123456.123456.123456.123456.123456.123456.123456.123456.123456.123456.123456.123456.123456.123456.123456"
  private val validKeyRole =
    "1234567890.1234567890.1234567890.1234567890.1234567890.1234567890.1234567890.1234567890.1234567890.1234567890.1234567890.1234567890.1234567890.1234567890.1234567890.1234567890.1234567890"
  private val wrongKey = "abcdefdsadsadsafdsfsadasdfdsfdfdsfdsfsadsdsaffds"

  override implicit val rorSettingsFileName: String = "/jwt_auth/readonlyrest.yml"

  override def clusterDependencies: List[DependencyDef] = List(
    wiremock(
      name = "EXT1",
      portWhenRunningOnWindows = 8080,
      mappings = "/jwt_auth/wiremock_jwt_validator_accepting.json",
      "/jwt_auth/wiremock_jwt_validator_rejecting.json"
    )
  )

  "rejectRequestWithoutAuthorizationHeader" in {
    val clusterStateManager = new CatManager(noBasicAuthClient, esVersion = esVersionUsed)

    val response = clusterStateManager.indices()
    response should have statusCode 403
  }

  "rejectTokenWithWrongKey" in {
    val jwt = Jwt(
      algo,
      wrongKey,
      claims = List(
        "user" := "user"
      )
    )
    val clusterStateManager = new CatManager(
      noBasicAuthClient,
      additionalHeaders = Map("Authorization" -> s"Bearer ${jwt.stringify()}"),
      esVersion = esVersionUsed
    )

    val response = clusterStateManager.indices()
    response should have statusCode 403
  }

  "rejectTokenWithoutUserClaim" in {
    val jwt = Jwt(algo, validKey, claims = List.empty)
    val clusterStateManager = new CatManager(
      noBasicAuthClient,
      additionalHeaders = Map("Authorization" -> s"Bearer ${jwt.stringify()}"),
      esVersion = esVersionUsed
    )

    val response = clusterStateManager.indices()
    response should have statusCode 403
  }

  "acceptValidTokenWithUserClaim" in {
    val jwt = Jwt(
      algo,
      validKey,
      claims = List(
        "user" := "user"
      )
    )
    val clusterStateManager = new CatManager(
      noBasicAuthClient,
      additionalHeaders = Map("Authorization" -> s"Bearer ${jwt.stringify()}"),
      esVersion = esVersionUsed
    )

    val response = clusterStateManager.indices()
    response should have statusCode 200
  }

  "acceptValidTokenWithUserClaimAndCustomHeader" in {
    val jwt = Jwt(
      algo,
      validKey,
      claims = List(
        "user" := "user"
      )
    )
    val clusterStateManager = new CatManager(
      noBasicAuthClient,
      additionalHeaders = Map("x-custom-header" -> s"${jwt.stringify()}"),
      esVersion = esVersionUsed
    )

    val response = clusterStateManager.indices()
    response should have statusCode 200
  }

  "acceptValidTokenWithUserClaimAndCustomHeaderAndCustomHeaderPrefix" in {
    val jwt = Jwt(
      algo,
      validKey,
      claims = List(
        "user" := "user"
      )
    )
    val clusterStateManager = new CatManager(
      noBasicAuthClient,
      additionalHeaders = Map("x-custom-header2" -> s"x-custom-prefix ${jwt.stringify()}"),
      esVersion = esVersionUsed
    )

    val response = clusterStateManager.indices()
    response should have statusCode 200
  }

  "rejectTokenWithUserClaimAndCustomHeader" in {
    val jwt = Jwt(
      algo,
      validKey,
      claims = List(
        "inexistent_claim" := "user"
      )
    )
    val clusterStateManager = new CatManager(
      noBasicAuthClient,
      additionalHeaders = Map("x-custom-header" -> s"${jwt.stringify()}"),
      esVersion = esVersionUsed
    )

    val response = clusterStateManager.indices()
    response should have statusCode 403
  }

  "rejectExpiredToken" in {
    val jwt = Jwt(
      algo,
      validKey,
      claims = List(
        "user" := "user",
        "exp" := 0L
      )
    )
    val clusterStateManager = new CatManager(
      noBasicAuthClient,
      additionalHeaders = Map("Authorization" -> s"Bearer ${jwt.stringify()}"),
      esVersion = esVersionUsed
    )

    val response = clusterStateManager.indices()
    response should have statusCode 403
  }

  "rejectTokenWithoutRolesClaim" in {
    val jwt = Jwt(algo, validKeyRole, claims = List.empty)
    val clusterStateManager = new CatManager(
      noBasicAuthClient,
      additionalHeaders = Map("Authorization" -> s"Bearer ${jwt.stringify()}"),
      esVersion = esVersionUsed
    )

    val response = clusterStateManager.indices()
    response should have statusCode 403
  }

  "rejectTokenWithWrongRolesClaim" in {
    val jwt = Jwt(
      algo,
      validKeyRole,
      claims = List(
        Claim(
          NonEmptyList.one(ClaimKey("roles")),
          List(
            Map("id" -> "role_wrong", "name" -> "Wrong").asJava,
          ).asJava
        )
      )
    )
    val clusterStateManager = new CatManager(
      noBasicAuthClient,
      additionalHeaders = Map("Authorization" -> s"Bearer ${jwt.stringify()}"),
      esVersion = esVersionUsed
    )

    val response = clusterStateManager.indices()
    response should have statusCode 403
  }

  "acceptValidTokenWithRolesClaim" in {
    val jwt = Jwt(
      algo,
      validKeyRole,
      claims = List(
        "user" := "user1",
        Claim(
          NonEmptyList.one(ClaimKey("roles")),
          List(
            Map("id" -> "role_viewer", "name" -> "Viewer").asJava,
            Map("id" -> "role_manager", "name" -> "Manager").asJava
          ).asJava
        )
      )
    )
    val clusterStateManager = new CatManager(
      noBasicAuthClient,
      additionalHeaders = Map("Authorization" -> s"Bearer ${jwt.stringify()}"),
      esVersion = esVersionUsed
    )

    val response = clusterStateManager.indices()
    response should have statusCode 200
  }

  "acceptSignedTokenWhenExternalValidatorAcceptsIt" in {
    val (_, privateKey) = Random.generateRsaRandomKeys
    val jwt = Jwt(privateKey, claims = List("user" := "user"))
    val clusterStateManager = new CatManager(
      noBasicAuthClient,
      additionalHeaders = Map("x-jwt-accepted-by-validator" -> s"Bearer ${jwt.stringify()}"),
      esVersion = esVersionUsed
    )

    val response = clusterStateManager.indices()
    response should have statusCode 200
  }

  "rejectSignedTokenWhenExternalValidatorRejectsIt" in {
    val (_, privateKey) = Random.generateRsaRandomKeys
    val jwt = Jwt(privateKey, claims = List("user" := "user"))
    val clusterStateManager = new CatManager(
      noBasicAuthClient,
      additionalHeaders = Map("x-jwt-rejected-by-validator" -> s"Bearer ${jwt.stringify()}"),
      esVersion = esVersionUsed
    )

    val response = clusterStateManager.indices()
    response should have statusCode 403
  }

}
