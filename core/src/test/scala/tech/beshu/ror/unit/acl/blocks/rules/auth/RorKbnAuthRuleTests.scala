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
package tech.beshu.ror.unit.acl.blocks.rules.auth

import org.scalatest.wordspec.AnyWordSpec
import tech.beshu.ror.accesscontrol.blocks.BlockContext.GeneralIndexRequestBlockContext
import tech.beshu.ror.accesscontrol.blocks.Decision.Denied.Cause
import tech.beshu.ror.accesscontrol.blocks.Decision.Denied.Cause.{AuthenticationFailed, GroupsAuthorizationFailed}
import tech.beshu.ror.accesscontrol.blocks.definitions.RorKbnDef
import tech.beshu.ror.accesscontrol.blocks.definitions.RorKbnDef.SignatureCheckMethod
import tech.beshu.ror.accesscontrol.blocks.metadata.BlockMetadata
import tech.beshu.ror.accesscontrol.blocks.rules.auth.{
  RorKbnAuthRule,
  RorKbnAuthenticationRule,
  RorKbnAuthorizationRule
}
import tech.beshu.ror.accesscontrol.blocks.{Block, BlockContext}
import tech.beshu.ror.accesscontrol.domain
import tech.beshu.ror.accesscontrol.domain.GroupIdLike.GroupId
import tech.beshu.ror.accesscontrol.domain.LoggedUser.DirectlyLoggedUser
import tech.beshu.ror.accesscontrol.domain.{Jwt as _, *}
import tech.beshu.ror.mocks.MockRequestContext
import tech.beshu.ror.syntax.*
import tech.beshu.ror.utils.TestsUtils.*
import tech.beshu.ror.utils.misc.JwtUtils.*
import tech.beshu.ror.utils.misc.Random
import tech.beshu.ror.utils.uniquelist.{UniqueList, UniqueNonEmptyList}

import java.security.Key
import scala.language.postfixOps

class RorKbnAuthRuleTests extends AnyWordSpec with BlockContextAssertion {

  "A RorKbnAuthRule" should {
    "match" when {
      "token has valid HS256 signature" in {
        val key: Key = Random.generateHmacRandomKey
        val jwt = Jwt(
          key,
          claims = List(
            "user" := "user1",
            "groups" := List("group1", "group2")
          )
        )
        assertMatchRule(
          configuredRorKbnDef = RorKbnDef(
            RorKbnDef.Name("test"),
            SignatureCheckMethod.Hmac(key.getEncoded)
          ),
          groupsLogic = GroupsLogic.AnyOf(GroupIds(UniqueNonEmptyList.of(GroupId("group2")))),
          tokenHeader = bearerHeader(jwt)
        ) { blockContext =>
          assertBlockContext(blockContext)(
            loggedUser = Some(DirectlyLoggedUser(User.Id("user1"))),
            jwt = Some(domain.Jwt.Payload(domain.Jwt.Claims(jwt.defaultClaims()))),
            currentGroup = Some(GroupId("group2")),
            availableGroups = UniqueList.of(group("group2")),
          )
        }
      }
      "token has valid RS256 signature" in {
        val (pub, secret) = Random.generateRsaRandomKeys
        val jwt = Jwt(
          secret,
          claims = List(
            "user" := "user1",
            "groups" := List("group1", "group2")
          )
        )
        assertMatchRule(
          configuredRorKbnDef = RorKbnDef(
            RorKbnDef.Name("test"),
            SignatureCheckMethod.Rsa(pub)
          ),
          groupsLogic = GroupsLogic.AnyOf(GroupIds(UniqueNonEmptyList.of(GroupId("group2")))),
          tokenHeader = bearerHeader(jwt),
        ) { blockContext =>
          assertBlockContext(blockContext)(
            loggedUser = Some(DirectlyLoggedUser(User.Id("user1"))),
            jwt = Some(domain.Jwt.Payload(domain.Jwt.Claims(jwt.defaultClaims()))),
            currentGroup = Some(GroupId("group2")),
            availableGroups = UniqueList.of(group("group2")),
          )
        }
      }
      "rule groups are defined and intersection between those groups and Ror Kbn ones is not empty (no preferred group)" in {
        val key: Key = Random.generateHmacRandomKey
        val jwt = Jwt(
          key,
          claims = List(
            "user" := "user1",
            "groups" := List("group1", "group2")
          )
        )
        assertMatchRule(
          configuredRorKbnDef = RorKbnDef(
            RorKbnDef.Name("test"),
            SignatureCheckMethod.Hmac(key.getEncoded)
          ),
          groupsLogic = GroupsLogic.AnyOf(
            GroupIds(
              UniqueNonEmptyList.of(GroupId("group3"), GroupId("group2")),
            )
          ),
          tokenHeader = bearerHeader(jwt)
        ) { blockContext =>
          assertBlockContext(blockContext)(
            loggedUser = Some(DirectlyLoggedUser(User.Id("user1"))),
            currentGroup = Some(GroupId("group2")),
            availableGroups = UniqueList.of(group("group2")),
            jwt = Some(domain.Jwt.Payload(domain.Jwt.Claims(jwt.defaultClaims())))
          )
        }
      }
      "rule groups are defined and intersection between those groups and Ror Kbn ones is not empty (with preferred group)" in {
        val key: Key = Random.generateHmacRandomKey
        val jwt = Jwt(
          key,
          claims = List(
            "user" := "user1",
            "groups" := List("group1", "group2")
          )
        )
        assertMatchRule(
          configuredRorKbnDef = RorKbnDef(
            RorKbnDef.Name("test"),
            SignatureCheckMethod.Hmac(key.getEncoded)
          ),
          groupsLogic = GroupsLogic.AnyOf(
            GroupIds(
              UniqueNonEmptyList.of(GroupId("group3"), GroupId("group2"))
            )
          ),
          tokenHeader = bearerHeader(jwt),
          preferredGroupId = Some(GroupId("group2"))
        ) { blockContext =>
          assertBlockContext(blockContext)(
            loggedUser = Some(DirectlyLoggedUser(User.Id("user1"))),
            currentGroup = Some(GroupId("group2")),
            availableGroups = UniqueList.of(group("group2")),
            jwt = Some(domain.Jwt.Payload(domain.Jwt.Claims(jwt.defaultClaims())))
          )
        }
      }
      "groups OR logic is used" when {
        "at least one allowed group matches the JWT groups (1)" in {
          val key: Key = Random.generateHmacRandomKey
          val jwt = Jwt(
            key,
            claims = List(
              "user" := "user1",
              "groups" := List("group1", "group2")
            )
          )
          assertMatchRule(
            configuredRorKbnDef = RorKbnDef(
              RorKbnDef.Name("test"),
              SignatureCheckMethod.Hmac(key.getEncoded)
            ),
            groupsLogic = GroupsLogic.AnyOf(
              GroupIds(
                UniqueNonEmptyList.of(GroupId("group3"), GroupId("group2")),
              )
            ),
            tokenHeader = bearerHeader(jwt)
          ) { blockContext =>
            assertBlockContext(blockContext)(
              loggedUser = Some(DirectlyLoggedUser(User.Id("user1"))),
              currentGroup = Some(GroupId("group2")),
              availableGroups = UniqueList.of(group("group2")),
              jwt = Some(domain.Jwt.Payload(domain.Jwt.Claims(jwt.defaultClaims())))
            )
          }
        }
        "at least one allowed group matches the JWT groups (2)" in {
          val key: Key = Random.generateHmacRandomKey
          val jwt = Jwt(
            key,
            claims = List(
              "user" := "user1",
              "groups" := List("group1", "group2")
            )
          )
          assertMatchRule(
            configuredRorKbnDef = RorKbnDef(
              RorKbnDef.Name("test"),
              SignatureCheckMethod.Hmac(key.getEncoded)
            ),
            groupsLogic = GroupsLogic.AnyOf(
              GroupIds(
                UniqueNonEmptyList.of(GroupIdLike.from("*3"), GroupIdLike.from("*2")),
              )
            ),
            tokenHeader = bearerHeader(jwt)
          ) { blockContext =>
            assertBlockContext(blockContext)(
              loggedUser = Some(DirectlyLoggedUser(User.Id("user1"))),
              currentGroup = Some(GroupId("group2")),
              availableGroups = UniqueList.of(group("group2")),
              jwt = Some(domain.Jwt.Payload(domain.Jwt.Claims(jwt.defaultClaims())))
            )
          }
        }
      }
      "groups AND logic is used" when {
        "all allowed groups match the JWT groups (1)" in {
          val key: Key = Random.generateHmacRandomKey
          val jwt = Jwt(
            key,
            claims = List(
              "user" := "user1",
              "groups" := List("group1", "group2", "group3")
            )
          )
          assertMatchRule(
            configuredRorKbnDef = RorKbnDef(
              RorKbnDef.Name("test"),
              SignatureCheckMethod.Hmac(key.getEncoded)
            ),
            groupsLogic = GroupsLogic.AllOf(
              GroupIds(
                UniqueNonEmptyList.of(GroupId("group3"), GroupId("group2")),
              )
            ),
            tokenHeader = bearerHeader(jwt)
          ) { blockContext =>
            assertBlockContext(blockContext)(
              loggedUser = Some(DirectlyLoggedUser(User.Id("user1"))),
              currentGroup = Some(GroupId("group3")),
              availableGroups = UniqueList.of(group("group3"), group("group2")),
              jwt = Some(domain.Jwt.Payload(domain.Jwt.Claims(jwt.defaultClaims())))
            )
          }
        }
        "all allowed groups match the JWT groups (2)" in {
          val key: Key = Random.generateHmacRandomKey
          val jwt = Jwt(
            key,
            claims = List(
              "user" := "user1",
              "groups" := List("group1", "group2", "group3")
            )
          )
          assertMatchRule(
            configuredRorKbnDef = RorKbnDef(
              RorKbnDef.Name("test"),
              SignatureCheckMethod.Hmac(key.getEncoded)
            ),
            groupsLogic = GroupsLogic.AllOf(
              GroupIds(
                UniqueNonEmptyList.of(GroupIdLike.from("*3"), GroupIdLike.from("*2")),
              )
            ),
            tokenHeader = bearerHeader(jwt)
          ) { blockContext =>
            assertBlockContext(blockContext)(
              loggedUser = Some(DirectlyLoggedUser(User.Id("user1"))),
              currentGroup = Some(GroupId("group3")),
              availableGroups = UniqueList.of(group("group3"), group("group2")),
              jwt = Some(domain.Jwt.Payload(domain.Jwt.Claims(jwt.defaultClaims())))
            )
          }
        }
      }
    }
    "not match" when {
      "token has invalid HS256 signature" in {
        val key1: Key = Random.generateHmacRandomKey
        val key2: Key = Random.generateHmacRandomKey
        val jwt2 = Jwt(
          key2,
          claims = List(
            "user" := "user1",
            "groups" := List("group1", "group2")
          )
        )
        assertNotMatchRule(
          configuredRorKbnDef = RorKbnDef(
            RorKbnDef.Name("test"),
            SignatureCheckMethod.Hmac(key1.getEncoded)
          ),
          groupsLogic = GroupsLogic.NotAnyOf(GroupIds(UniqueNonEmptyList.of(GroupId("not-used-group")))),
          tokenHeader = bearerHeader(jwt2),
          denialCause = AuthenticationFailed("Invalid or expired ROR Kibana token"),
        )
      }
      "token has invalid RS256 signature" in {
        val (pub, _) = Random.generateRsaRandomKeys
        val (_, secret) = Random.generateRsaRandomKeys
        val jwt = Jwt(
          secret,
          claims = List(
            "user" := "user1",
            "groups" := List("group1", "group2")
          )
        )
        assertNotMatchRule(
          configuredRorKbnDef = RorKbnDef(
            RorKbnDef.Name("test"),
            SignatureCheckMethod.Rsa(pub)
          ),
          groupsLogic = GroupsLogic.NotAnyOf(GroupIds(UniqueNonEmptyList.of(GroupId("not-used-group")))),
          tokenHeader = bearerHeader(jwt),
          denialCause = AuthenticationFailed("Invalid or expired ROR Kibana token"),
        )
      }
      "userId isn't passed in JWT token claim" in {
        val key: Key = Random.generateHmacRandomKey
        val jwt = Jwt(
          key,
          claims = List(
            "userId" := "user1",
            "groups" := List("group1", "group2")
          )
        )
        assertNotMatchRule(
          configuredRorKbnDef = RorKbnDef(
            RorKbnDef.Name("test"),
            SignatureCheckMethod.Hmac(key.getEncoded)
          ),
          groupsLogic = GroupsLogic.NotAnyOf(GroupIds(UniqueNonEmptyList.of(GroupId("not-used-group")))),
          tokenHeader = bearerHeader(jwt),
          denialCause = AuthenticationFailed("User claim not found in ROR Kibana token")
        )
      }
      "groups aren't passed in JWT token claim while some groups are defined in settings" in {
        val key: Key = Random.generateHmacRandomKey
        val jwt = Jwt(
          key,
          claims = List(
            "user" := "user1",
            "userGroups" := List("group1", "group2")
          )
        )
        assertNotMatchRule(
          configuredRorKbnDef = RorKbnDef(
            RorKbnDef.Name("test"),
            SignatureCheckMethod.Hmac(key.getEncoded)
          ),
          groupsLogic = GroupsLogic.AnyOf(
            GroupIds(
              UniqueNonEmptyList.of(GroupId("g1"))
            )
          ),
          tokenHeader = bearerHeader(jwt),
          denialCause = GroupsAuthorizationFailed("Groups claim not found in ROR Kibana token")
        )
      }
      "rule groups are defined with 'or' logic and intersection between those groups and ROR Kbn ones is empty" in {
        val key: Key = Random.generateHmacRandomKey
        val jwt = Jwt(
          key,
          claims = List(
            "user" := "user1",
            "groups" := List("group1", "group2")
          )
        )
        assertNotMatchRule(
          configuredRorKbnDef = RorKbnDef(
            RorKbnDef.Name("test"),
            SignatureCheckMethod.Hmac(key.getEncoded)
          ),
          groupsLogic = GroupsLogic.AnyOf(
            GroupIds(
              UniqueNonEmptyList.of(GroupId("group3"), GroupId("group4")),
            )
          ),
          tokenHeader = bearerHeader(jwt),
          denialCause = GroupsAuthorizationFailed("None of the user's groups match the configured groups")
        )
      }
      "rule groups are defined with 'and' logic and intersection between those groups and ROR Kbn ones is empty" in {
        val key: Key = Random.generateHmacRandomKey
        val jwt = Jwt(
          key,
          claims = List(
            "user" := "user1",
            "groups" := List("group1", "group2")
          )
        )
        assertNotMatchRule(
          configuredRorKbnDef = RorKbnDef(
            RorKbnDef.Name("test"),
            SignatureCheckMethod.Hmac(key.getEncoded)
          ),
          groupsLogic = GroupsLogic.AllOf(
            GroupIds(
              UniqueNonEmptyList.of(GroupId("group2"), GroupId("group3")),
            )
          ),
          tokenHeader = bearerHeader(jwt),
          denialCause = GroupsAuthorizationFailed("None of the user's groups match the configured groups")
        )
      }
      "preferred group is not on the groups list from JWT" in {
        val key: Key = Random.generateHmacRandomKey
        val jwt = Jwt(
          key,
          claims = List(
            "user" := "user1",
            "groups" := List("group1", "group2")
          )
        )
        assertNotMatchRule(
          configuredRorKbnDef = RorKbnDef(
            RorKbnDef.Name("test"),
            SignatureCheckMethod.Hmac(key.getEncoded)
          ),
          groupsLogic = GroupsLogic.NotAnyOf(GroupIds(UniqueNonEmptyList.of(GroupId("not-used-group")))),
          tokenHeader = bearerHeader(jwt),
          preferredGroupId = Some(GroupId("group5")),
          denialCause = GroupsAuthorizationFailed("Current group is not allowed")
        )
      }
      "preferred group is not on the permitted groups list" in {
        val key: Key = Random.generateHmacRandomKey
        val jwt = Jwt(
          key,
          claims = List(
            "user" := "user1",
            "groups" := List("group5", "group2")
          )
        )
        assertNotMatchRule(
          configuredRorKbnDef = RorKbnDef(
            RorKbnDef.Name("test"),
            SignatureCheckMethod.Hmac(key.getEncoded)
          ),
          groupsLogic = GroupsLogic.AnyOf(
            GroupIds(
              UniqueNonEmptyList.of(GroupId("group3"), GroupId("group2"))
            )
          ),
          tokenHeader = bearerHeader(jwt),
          preferredGroupId = Some(GroupId("group5")),
          denialCause = GroupsAuthorizationFailed("Current group is not allowed")
        )
      }
    }
  }

  private def assertMatchRule(
      configuredRorKbnDef: RorKbnDef,
      groupsLogic: GroupsLogic,
      tokenHeader: Header,
      preferredGroupId: Option[GroupId] = None
  )(blockContextAssertion: BlockContext => Unit): Unit =
    assertRule(
      configuredRorKbnDef,
      groupsLogic,
      tokenHeader,
      preferredGroupId,
      RuleCheckAssertion.RulePermitted(blockContextAssertion)
    )

  private def assertNotMatchRule(
      configuredRorKbnDef: RorKbnDef,
      groupsLogic: GroupsLogic,
      tokenHeader: Header,
      preferredGroupId: Option[GroupId] = None,
      denialCause: Cause
  ): Unit =
    assertRule(
      configuredRorKbnDef,
      groupsLogic,
      tokenHeader,
      preferredGroupId,
      RuleCheckAssertion.RuleDenied(denialCause)
    )

  private def assertRule(
      configuredRorKbnDef: RorKbnDef,
      groupsLogic: GroupsLogic,
      tokenHeader: Header,
      preferredGroupId: Option[GroupId],
      assertion: RuleCheckAssertion
  ): Unit = {
    val rule = new RorKbnAuthRule(
      authentication =
        new RorKbnAuthenticationRule(RorKbnAuthenticationRule.Settings(configuredRorKbnDef), CaseSensitivity.Enabled),
      authorization = new RorKbnAuthorizationRule(RorKbnAuthorizationRule.Settings(configuredRorKbnDef, groupsLogic)),
    )
    val requestContext = MockRequestContext.indices.withHeaders(
      preferredGroupId.map(_.toCurrentGroupHeader).toSeq :+ tokenHeader
    )
    val blockContext = GeneralIndexRequestBlockContext(
      block = mock[Block],
      requestContext = requestContext,
      blockMetadata = BlockMetadata.from(requestContext),
      responseHeaders = Set.empty,
      responseTransformations = List.empty,
      filteredIndices = Set.empty,
      allAllowedIndices = Set.empty,
      allAllowedClusters = Set.empty
    )
    rule.checkAndAssert(blockContext, assertion)
  }

}
