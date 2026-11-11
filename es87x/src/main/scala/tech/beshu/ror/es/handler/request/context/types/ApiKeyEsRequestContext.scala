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
package tech.beshu.ror.es.handler.request.context.types

import monix.eval.Task
import org.elasticsearch.action.{ActionRequest, ActionResponse}
import org.elasticsearch.index.query.{QueryBuilder, QueryBuilders}
import org.elasticsearch.threadpool.ThreadPool
import org.joor.Reflect.on
import tech.beshu.ror.accesscontrol.AccessControlList.AccessControlStaticContext
import tech.beshu.ror.accesscontrol.blocks.Block
import tech.beshu.ror.accesscontrol.blocks.BlockContext.GeneralNonIndexRequestBlockContext
import tech.beshu.ror.accesscontrol.blocks.metadata.BlockMetadata
import tech.beshu.ror.accesscontrol.domain.*
import tech.beshu.ror.accesscontrol.request.RequestContext
import tech.beshu.ror.es.handler.AclAwareRequestFilter.EsContext
import tech.beshu.ror.es.handler.request.context.types.ApiKeyEsRequestContext.ApiKeyAction
import tech.beshu.ror.es.handler.request.context.{BaseEsRequestContext, EsRequest, ModificationResult}
import tech.beshu.ror.syntax.*
import tech.beshu.ror.utils.uniquelist.UniqueNonEmptyList

import java.util as ju
import scala.jdk.CollectionConverters.*
import scala.util.{Failure, Success, Try}

// ES sees each caller as the same internal user. Thus ROR does the owner checks of the API key actions.
// The ACL decides who can call an action. This context limits the API keys that the action changes or shows.
class ApiKeyEsRequestContext private (
    actionRequest: ActionRequest,
    apiKeyAction: Try[ApiKeyAction],
    storedApiKeys: Try[Map[ApiKeyId, StoredApiKey]],
    esContext: EsContext,
    aclContext: AccessControlStaticContext,
    override val threadPool: ThreadPool
) extends BaseEsRequestContext[GeneralNonIndexRequestBlockContext](esContext)
    with EsRequest[GeneralNonIndexRequestBlockContext] {

  private val policy = aclContext.apiKeyManagementPolicy

  override def initialBlockContext(block: Block): GeneralNonIndexRequestBlockContext =
    GeneralNonIndexRequestBlockContext(
      block = block,
      requestContext = this,
      blockMetadata = BlockMetadata.from(this),
      responseHeaders = Set.empty,
      responseTransformations = List.empty
    )

  override def requestedIndices: Option[Set[RequestedIndex[ClusterIndexName]]] = None

  override protected def modifyRequest(blockContext: GeneralNonIndexRequestBlockContext): ModificationResult = {
    implicit val requestId: RequestId = blockContext.requestContext.id.toRequestId
    val caller = policy.callerFrom(blockContext.blockMetadata)
    apiKeyAction match {
      case Failure(ex) =>
        logger.error("Cannot read the API key request", ex)
        ModificationResult.CannotModify
      case Success(action) => modifyRequest(action, caller, blockContext.blockMetadata)
    }
  }

  private def modifyRequest(apiKeyAction: ApiKeyAction, caller: ApiKeyCaller, blockMetadata: BlockMetadata)(
      implicit requestId: RequestId
  ): ModificationResult = {
    apiKeyAction match {
      case ApiKeyAction.Create(sourceApiKeyId) =>
        setOwnerOfNewApiKey(blockMetadata, sourceApiKeyId)
      case ApiKeyAction.CreateCrossCluster =>
        checkCrossClusterCreation(caller, blockMetadata)
      case ApiKeyAction.Get =>
        caller match {
          case ApiKeyCaller.Admin => ModificationResult.Modified
          case _                  => ModificationResult.UpdateResponse.sync(onlyManagedApiKeysIn(_, caller))
        }
      case ApiKeyAction.Query =>
        caller match {
          case ApiKeyCaller.Admin => ModificationResult.Modified
          case _                  => limitQueryToOwnedApiKeys(caller)
        }
      case ApiKeyAction.Invalidate =>
        caller match {
          case ApiKeyCaller.Admin => ModificationResult.Modified
          case _                  => checkInvalidation(caller)
        }
      case ApiKeyAction.Update(ids) =>
        checkUpdate(caller, ids)
    }
  }

  private def setOwnerOfNewApiKey(blockMetadata: BlockMetadata, sourceApiKeyId: Option[ApiKeyId])(
      implicit requestId: RequestId
  ): ModificationResult = {
    policy.ownerOfNewKey(blockMetadata) match {
      case Left(reason) =>
        logger.debug(reason)
        ModificationResult.ShouldBeInterrupted
      case Right(None) if sourceApiKeyId.isEmpty =>
        ModificationResult.Modified
      case Right(owner) =>
        // A clone with no owner must not get the owner of the source API key
        newApiKeyClientMetadata(sourceApiKeyId).flatMap { clientMetadata =>
          val metadata = owner match {
            case Some(id) => ApiKeyRorMetadata.withOwner(clientMetadata, id)
            case None     => ApiKeyRorMetadata.withoutRorObject(clientMetadata)
          }
          Try(on(actionRequest).call("setMetadata", metadata))
        } match {
          case Success(_) =>
            ModificationResult.Modified
          case Failure(ex) =>
            logger.error("Cannot set the owner of the new API key", ex)
            ModificationResult.CannotModify
        }
    }
  }

  // A cross-cluster API key has no owner. Thus only an admin can create it and see it.
  private def checkCrossClusterCreation(caller: ApiKeyCaller, blockMetadata: BlockMetadata)(
      implicit requestId: RequestId
  ): ModificationResult = {
    (caller, policy.ownerOfNewKey(blockMetadata)) match {
      case (_, Left(reason)) =>
        logger.debug(reason)
        ModificationResult.ShouldBeInterrupted
      case (ApiKeyCaller.Admin, Right(_)) =>
        ModificationResult.Modified
      case (ApiKeyCaller.Regular(_) | ApiKeyCaller.Anonymous, Right(_)) =>
        logger.debug("Only an API key admin can create a cross-cluster API key")
        ModificationResult.ShouldBeInterrupted
    }
  }

  // A clone with no client metadata gets the metadata of the source API key. The owner of the source key does not
  // go to the clone, because ROR sets the owner of the clone.
  private def newApiKeyClientMetadata(sourceApiKeyId: Option[ApiKeyId]): Try[ju.Map[String, AnyRef]] = {
    metadataOf(actionRequest).flatMap {
      case null =>
        sourceApiKeyId match {
          case Some(id) =>
            storedApiKeys.flatMap { apiKeys =>
              apiKeys.get(id).map(_.metadata) match {
                case Some(metadata) => Success(metadata)
                case None => Failure(new IllegalStateException(s"Cannot find the source API key '${id.value.value}'"))
              }
            }
          case None =>
            Success(null)
        }
      case clientMetadata =>
        Success(clientMetadata)
    }
  }

  private def onlyManagedApiKeysIn(response: ActionResponse, caller: ApiKeyCaller): ActionResponse = {
    def isManaged(apiKey: AnyRef) =
      policy.mayManage(caller, on(apiKey).call("getMetadata").get[ju.Map[String, AnyRef]])

    val constructor = response.getClass.getConstructor(classOf[ju.Collection[?]])
    if (hasMethod(response, "getApiKeyInfoList")) {
      val items = on(response).call("getApiKeyInfoList").get[ju.List[AnyRef]].asScala.toList
      constructor.newInstance(items.filter(item => isManaged(on(item).call("apiKeyInfo").get[AnyRef])).asJava)
    } else {
      val apiKeys = on(response).call("getApiKeyInfos").get[Array[AnyRef]].toList
      constructor.newInstance(apiKeys.filter(isManaged).asJava)
    }
  }

  // The filter is in a `bool` query that wraps the client query. Thus the paging and the aggregations stay correct.
  private def limitQueryToOwnedApiKeys(caller: ApiKeyCaller)(
      implicit requestId: RequestId
  ): ModificationResult = {
    val ownerFilter: QueryBuilder = caller match {
      case ApiKeyCaller.Regular(id) =>
        QueryBuilders
          .termQuery(ApiKeyRorMetadata.ownerField, id.value.value)
          .caseInsensitive(policy.userIdCaseSensitivity == CaseSensitivity.Disabled)
      case ApiKeyCaller.Admin | ApiKeyCaller.Anonymous =>
        QueryBuilders.boolQuery().mustNot(QueryBuilders.matchAllQuery())
    }
    Try {
      val query = QueryBuilders.boolQuery().filter(ownerFilter)
      Option(on(actionRequest).call("getQueryBuilder").get[QueryBuilder]).foreach(query.must)
      on(actionRequest).set("queryBuilder", query)
    } match {
      case Success(_) =>
        ModificationResult.Modified
      case Failure(ex) =>
        logger.error("Cannot limit the API key query to the API keys of the user", ex)
        ModificationResult.CannotModify
    }
  }

  // ES selects all API keys for the owner, user, realm and name forms, because ES sees each caller as the same user.
  // Thus a caller who is not an admin can invalidate only by API key IDs. The owner flag can come with the IDs,
  // because ES then selects only the keys with these IDs.
  private def checkInvalidation(caller: ApiKeyCaller)(
      implicit requestId: RequestId
  ): ModificationResult = {
    val result = for {
      ids <- ApiKeyEsRequestContext.idsToInvalidateIn(actionRequest)
      otherCriteria <- Try {
        List("getRealmName", "getUserName", "getName")
          .exists(method => Option(on(actionRequest).call(method).get[String]).exists(_.nonEmpty))
      }
      apiKeys <- storedApiKeys
    } yield {
      ids match {
        case Some(apiKeyIds) if !otherCriteria && mayInvalidateAll(caller, apiKeyIds, apiKeys) =>
          ModificationResult.Modified
        case _ =>
          logger.debug("A user who is not an API key admin can invalidate only own API keys, and only by their IDs")
          ModificationResult.ShouldBeInterrupted
      }
    }
    result match {
      case Success(modificationResult) =>
        modificationResult
      case Failure(ex) =>
        logger.error("Cannot check the API key invalidation request", ex)
        ModificationResult.CannotModify
    }
  }

  // ES replaces the client fields of the metadata. ROR keeps the stored `_ror` object, so the owner does not change.
  // The patched ES validation lets the client send a `_ror` object, because the get and query APIs show it. ROR
  // replaces it with the stored `_ror` object, or removes it when the API key has no stored `_ror` object.
  private def checkUpdate(caller: ApiKeyCaller, ids: UniqueNonEmptyList[ApiKeyId])(
      implicit requestId: RequestId
  ): ModificationResult = {
    val result = for {
      apiKeys <- storedApiKeys
      clientMetadata <- metadataOf(actionRequest)
    } yield {
      if (!mayManageAll(caller, ids, apiKeys)) {
        logger.debug("A user who is not an API key admin can update only own API keys")
        ModificationResult.ShouldBeInterrupted
      } else {
        Option(clientMetadata) match {
          case None =>
            ModificationResult.Modified
          case Some(metadata) =>
            ids.toList.map(id => apiKeys.get(id).flatMap(_.rorObject)).distinct match {
              case None :: Nil =>
                on(actionRequest).set("metadata", ApiKeyRorMetadata.withoutRorObject(metadata))
                ModificationResult.Modified
              case Some(rorObject) :: Nil =>
                on(actionRequest).set("metadata", ApiKeyRorMetadata.withRorObject(metadata, rorObject))
                ModificationResult.Modified
              case _ =>
                logger.debug("One update request cannot set the metadata of API keys that have different owners")
                ModificationResult.ShouldBeInterrupted
            }
        }
      }
    }
    result match {
      case Success(modificationResult) =>
        modificationResult
      case Failure(ex) =>
        logger.error("Cannot check the API key update request", ex)
        ModificationResult.CannotModify
    }
  }

  private def mayManageAll(
      caller: ApiKeyCaller,
      ids: UniqueNonEmptyList[ApiKeyId],
      apiKeys: Map[ApiKeyId, StoredApiKey]
  ) =
    ids.toList.forall(id => policy.mayManage(caller, apiKeys.get(id).flatMap(_.owner)))

  // An ID that ES does not know selects no API key. Thus there is nothing to check for it.
  private def mayInvalidateAll(
      caller: ApiKeyCaller,
      ids: UniqueNonEmptyList[ApiKeyId],
      apiKeys: Map[ApiKeyId, StoredApiKey]
  ) =
    ids.toList.forall(id => apiKeys.get(id).forall(apiKey => policy.mayManage(caller, apiKey.owner)))

  private def metadataOf(request: ActionRequest): Try[ju.Map[String, AnyRef]] =
    Try(on(request).call("getMetadata").get[ju.Map[String, AnyRef]])

  private def hasMethod(obj: AnyRef, name: String) =
    obj.getClass.getMethods.exists(m => m.getName == name && m.getParameterCount == 0)

}

object ApiKeyEsRequestContext {

  sealed trait ApiKeyAction

  object ApiKeyAction {
    // The source API key ID is set for a clone only
    final case class Create(sourceApiKeyId: Option[ApiKeyId]) extends ApiKeyAction
    case object CreateCrossCluster extends ApiKeyAction
    case object Get extends ApiKeyAction
    case object Query extends ApiKeyAction
    case object Invalidate extends ApiKeyAction
    final case class Update(ids: UniqueNonEmptyList[ApiKeyId]) extends ApiKeyAction
  }

  // The grant action is not here. Its API keys have no owner.
  def unapply(arg: ReflectionBasedActionRequest): Option[Task[ApiKeyEsRequestContext]] = {
    val request = arg.esContext.actionRequest
    apiKeyActionFrom(arg.esContext.action, request).map { apiKeyAction =>
      storedApiKeysFor(apiKeyAction, request, arg.esContext).map { storedApiKeys =>
        new ApiKeyEsRequestContext(request, apiKeyAction, storedApiKeys, arg.esContext, arg.aclContext, arg.threadPool)
      }
    }
  }

  private def apiKeyActionFrom(action: Action, request: ActionRequest): Option[Try[ApiKeyAction]] =
    action.value match {
      case "cluster:admin/xpack/security/api_key/create" =>
        Some(Success(ApiKeyAction.Create(None)))
      case "cluster:admin/xpack/security/cross_cluster/api_key/create" =>
        Some(Success(ApiKeyAction.CreateCrossCluster))
      case "cluster:admin/xpack/security/api_key/clone" =>
        Some(Try(Some(sourceApiKeyIdOf(request))).map(ApiKeyAction.Create.apply))
      case "cluster:admin/xpack/security/api_key/get" =>
        Some(Success(ApiKeyAction.Get))
      case "cluster:admin/xpack/security/api_key/query" =>
        Some(Success(ApiKeyAction.Query))
      case "cluster:admin/xpack/security/api_key/invalidate" =>
        Some(Success(ApiKeyAction.Invalidate))
      case "cluster:admin/xpack/security/api_key/update" | "cluster:admin/xpack/security/api_key/bulk_update" |
          "cluster:admin/xpack/security/cross_cluster/api_key/update" =>
        Some(updatedApiKeyIdsOf(request).map(ApiKeyAction.Update.apply))
      case _ =>
        None
    }

  private def sourceApiKeyIdOf(request: ActionRequest): ApiKeyId = {
    val credentials = on(request).call("getSourceApiKey").get[AnyRef]
    ApiKeyId
      .from(on(credentials).call("getId").get[String])
      .getOrElse(throw new IllegalStateException("The source API key has no ID"))
  }

  private def updatedApiKeyIdsOf(request: ActionRequest): Try[UniqueNonEmptyList[ApiKeyId]] = Try {
    val ids =
      if (request.getClass.getMethods.exists(m => m.getName == "getIds" && m.getParameterCount == 0)) {
        on(request).call("getIds").get[AnyRef] match {
          case ids: ju.Collection[?] => ids.asScala.toList.map(_.toString)
          case ids: Array[String]    => ids.toList
          case other => throw new IllegalStateException(s"Unknown type of API key IDs: ${other.getClass.getName}")
        }
      } else {
        List(on(request).call("getId").get[String])
      }
    apiKeyIdsFrom(ids).getOrElse(throw new IllegalStateException("The update request has no API key IDs"))
  }

  private def idsToInvalidateIn(request: ActionRequest): Try[Option[UniqueNonEmptyList[ApiKeyId]]] =
    Try(Option(on(request).call("getIds").get[Array[String]]))
      .map(_.flatMap(ids => apiKeyIdsFrom(ids.toList)))

  private def apiKeyIdsFrom(ids: Iterable[String]): Option[UniqueNonEmptyList[ApiKeyId]] =
    UniqueNonEmptyList.from(ids.flatMap(ApiKeyId.from))

  private def storedApiKeysFor(
      apiKeyAction: Try[ApiKeyAction],
      request: ActionRequest,
      esContext: EsContext
  ): Task[Try[Map[ApiKeyId, StoredApiKey]]] = {
    val ids = apiKeyAction.toOption.flatMap {
      case ApiKeyAction.Create(sourceApiKeyId) => sourceApiKeyId.map(UniqueNonEmptyList.of(_))
      case ApiKeyAction.Invalidate             => idsToInvalidateIn(request).toOption.flatten
      case ApiKeyAction.Update(updatedIds)     => Some(updatedIds)
      case ApiKeyAction.CreateCrossCluster | ApiKeyAction.Get | ApiKeyAction.Query => None
    }
    ids match {
      case Some(apiKeyIds) =>
        implicit val requestId: RequestId = RequestContext.Id.from(esContext).toRequestId
        esContext.esServices.apiKeyService
          .findApiKeys(apiKeyIds)
          .map(Success(_))
          .onErrorRecover { case ex => Failure(ex) }
      case None =>
        Task.now(Success(Map.empty))
    }
  }

}
