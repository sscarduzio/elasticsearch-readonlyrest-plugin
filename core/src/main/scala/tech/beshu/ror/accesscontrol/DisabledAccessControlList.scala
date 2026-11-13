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
package tech.beshu.ror.accesscontrol

import monix.eval.Task
import tech.beshu.ror.accesscontrol.AccessControlList.{
  AccessControlStaticContext,
  RegularRequestResult,
  UserMetadataRequestResult
}
import tech.beshu.ror.accesscontrol.blocks.BlockContext.UserMetadataRequestBlockContext
import tech.beshu.ror.accesscontrol.blocks.{Block, BlockContext, BlockContextUpdater}
import tech.beshu.ror.accesscontrol.domain.{ApiKeyManagementPolicy, CaseSensitivity, Header}
import tech.beshu.ror.accesscontrol.factory.GlobalSettings
import tech.beshu.ror.accesscontrol.request.{RequestContext, UserMetadataRequestContext}
import tech.beshu.ror.syntax.*

object DisabledAccessControlList extends AccessControlList {

  override val description: String = "Disabled ROR ACL"

  override def handleRegularRequest[B <: BlockContext: BlockContextUpdater](
      requestContext: RequestContext.Aux[B]
  ): Task[(RegularRequestResult[B], History[B])] =
    Task.now(RegularRequestResult.PassedThrough[B]() -> History.empty[B])

  override def handleMetadataRequest(
      requestContext: UserMetadataRequestContext.Aux[UserMetadataRequestBlockContext]
  ): Task[(UserMetadataRequestResult, History[UserMetadataRequestBlockContext])] =
    Task.now(UserMetadataRequestResult.PassedThrough -> History.empty)

  override val staticContext: AccessControlList.AccessControlStaticContext = new AccessControlStaticContext {
    override val usedFlsEngineInFieldsRule: Option[GlobalSettings.FlsEngine] = None
    override val doesRequirePassword: Boolean = false
    override val forbiddenRequestMessage: String = ""
    override val obfuscatedHeaders: Set[Header.Name] = Set.empty
    override val apiKeyManagementPolicy: ApiKeyManagementPolicy = new ApiKeyManagementPolicy(CaseSensitivity.Enabled)
  }

  override def withBlockTransformation(f: Block => Block): AccessControlList = DisabledAccessControlList

}
