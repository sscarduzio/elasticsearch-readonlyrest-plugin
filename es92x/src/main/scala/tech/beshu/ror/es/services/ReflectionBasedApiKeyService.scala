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
import org.elasticsearch.ElasticsearchSecurityException
import org.elasticsearch.action.ActionListener
import org.elasticsearch.common.bytes.BytesReference
import org.elasticsearch.common.settings.SecureString
import org.elasticsearch.threadpool.ThreadPool
import org.joor.Reflect.{on, onClass}
import tech.beshu.ror.accesscontrol.domain.{ApiKeyId, AuthorizationToken, RequestId, StoredApiKey}
import tech.beshu.ror.es.services.ApiKeyService.ApiKeyValidationResult
import tech.beshu.ror.es.utils.EsCalls.esCall
import tech.beshu.ror.utils.uniquelist.UniqueNonEmptyList
import tech.beshu.ror.utils.{AccessControllerHelper, RequestIdAwareLogging}

import java.lang.reflect.Method
import java.util as ju
import scala.jdk.CollectionConverters.*
import scala.util.{Failure, Success, Try, Using}

class ReflectionBasedApiKeyService(threadPool: ThreadPool) extends ApiKeyService {

  private lazy val underlying = ApiKeyServiceRef.getInstance match {
    case Success(ref) => new ApiKeyServiceRefAvailable(ref, threadPool)
    case Failure(ex)  => new ApiKeyServiceRefNotAvailable(ex)
  }

  override def validateToken(token: AuthorizationToken)(
      implicit requestId: RequestId
  ): Task[ApiKeyValidationResult] =
    underlying.validateToken(token)

  override def findApiKeys(ids: UniqueNonEmptyList[ApiKeyId])(
      implicit requestId: RequestId
  ): Task[Map[ApiKeyId, StoredApiKey]] =
    underlying.findApiKeys(ids)

}

private class ApiKeyServiceRefAvailable(apiKeyServiceRef: Any, threadPool: ThreadPool)
    extends ApiKeyService
    with RequestIdAwareLogging {

  private val apiKeyType: Try[AnyRef] = Try {
    val classLoader = apiKeyServiceRef.getClass.getClassLoader
    val apiKeyTypeClass =
      Class.forName("org.elasticsearch.xpack.core.security.action.apikey.ApiKey$Type", true, classLoader)
    onClass(apiKeyTypeClass)
      .call("valueOf", "REST")
      .get[AnyRef]
  }

  override def validateToken(token: AuthorizationToken)(
      implicit requestId: RequestId
  ): Task[ApiKeyValidationResult] = {
    parseApiKey(token) match {
      case Success(Some(apiKey)) =>
        authenticateApiKey(apiKey)
      case Success(None) =>
        logger.warn("Token cannot be parsed as ApiKey")
        Task.now(ApiKeyValidationResult.Invalid)
      case Failure(ex) =>
        logger.warn("Token cannot be parsed as ApiKey", ex)
        Task.now(ApiKeyValidationResult.Invalid)
    }
  }

  override def findApiKeys(ids: UniqueNonEmptyList[ApiKeyId])(
      implicit requestId: RequestId
  ): Task[Map[ApiKeyId, StoredApiKey]] = {
    val idStrings = ids.toList.map(_.value.value)
    getApiKeysMethod match {
      case Success(method) if method.getParameterTypes.apply(3) == classOf[Array[String]] =>
        callGetApiKeys(method, idStrings.toArray).map(storedApiKeysFrom)
      case Success(method) =>
        Task
          .parSequence(idStrings.map(id => callGetApiKeys(method, id)))
          .map(apiKeys => storedApiKeysFrom(apiKeys.flatten))
      case Failure(ex) =>
        Task.raiseError(ex)
    }
  }

  private def parseApiKey(token: AuthorizationToken): Try[Option[AnyRef]] =
    Using(new SecureString(token.value.value.toArray)) { secureString =>
      apiKeyType
        .flatMap { `type` =>
          Try(Option(on(apiKeyServiceRef).call("parseApiKey", secureString, null, `type`).get[AnyRef]))
        }
    }.flatten

  private def authenticateApiKey(apiKeyCredentials: AnyRef): Task[ApiKeyValidationResult] = {
    esCall[AnyRef](on(apiKeyServiceRef).call("tryAuthenticate", threadPool.getThreadContext, apiKeyCredentials, _))
      .map(validationResultFrom)
      .onErrorRecover {
        case _: ElasticsearchSecurityException => ApiKeyValidationResult.Invalid
        case ex                                => throw ex
      }
  }

  private def validationResultFrom(authenticationResult: AnyRef): ApiKeyValidationResult = {
    Option(authenticationResult)
      .filter(result => on(result).call("isAuthenticated").get[Boolean])
      .map { result =>
        val metadata = on(result).call("getMetadata").get[ju.Map[String, AnyRef]]
        ApiKeyValidationResult.from(
          id = stringFrom(metadata, "_security_api_key_id"),
          name = stringFrom(metadata, "_security_api_key_name"),
          metadataJson = Option(metadata.get("_security_api_key_metadata")).collect { case bytes: BytesReference =>
            bytes.utf8ToString()
          }
        )
      }
      .getOrElse(ApiKeyValidationResult.Invalid)
  }

  private def stringFrom(metadata: ju.Map[String, AnyRef], key: String) =
    Option(metadata.get(key)).collect { case value: String => value }.getOrElse("")

  // The signature of `getApiKeys` changes between ES versions. The first four parameters are always the realm
  // name(s), the user name, the API key name and the API key ID(s). The flags that follow are `false`.
  private lazy val getApiKeysMethod: Try[Method] = Try {
    apiKeyServiceRef.getClass.getMethods
      .find { method =>
        method.getName == "getApiKeys" &&
        method.getParameterCount >= 5 &&
        method.getParameterTypes.last == classOf[ActionListener[?]]
      }
      .getOrElse(throw new IllegalStateException("Cannot find the ApiKeyService.getApiKeys method"))
  }

  private def callGetApiKeys(method: Method, ids: AnyRef): Task[List[AnyRef]] = {
    esCall[AnyRef] { listener =>
      val arguments = method.getParameterTypes.zipWithIndex.map {
        case (_, 3)                                                            => ids
        case (parameterType, _) if parameterType == classOf[Boolean]           => java.lang.Boolean.FALSE
        case (parameterType, _) if parameterType == classOf[ActionListener[?]] => listener
        case _                                                                 => null
      }
      method.invoke(apiKeyServiceRef, arguments: _*)
    }.map(apiKeysFrom)
  }

  // ES gives a collection of API keys or a response that holds them
  private def apiKeysFrom(response: AnyRef): List[AnyRef] = response match {
    case null                      => List.empty
    case apiKeys: ju.Collection[?] => apiKeys.asScala.toList.map(_.asInstanceOf[AnyRef])
    case getApiKeyResponse if hasMethod(getApiKeyResponse, "getApiKeyInfoList") =>
      on(getApiKeyResponse)
        .call("getApiKeyInfoList")
        .get[ju.List[AnyRef]]
        .asScala
        .toList
        .map(item => on(item).call("apiKeyInfo").get[AnyRef])
    case getApiKeyResponse =>
      on(getApiKeyResponse).call("getApiKeyInfos").get[Array[AnyRef]].toList
  }

  private def storedApiKeysFrom(apiKeys: List[AnyRef]): Map[ApiKeyId, StoredApiKey] =
    apiKeys.flatMap { apiKey =>
      ApiKeyId
        .from(on(apiKey).call("getId").get[String])
        .map(id => id -> StoredApiKey(id, Option(on(apiKey).call("getMetadata").get[ju.Map[String, AnyRef]]).orNull))
    }.toMap

  private def hasMethod(obj: AnyRef, name: String) =
    obj.getClass.getMethods.exists(m => m.getName == name && m.getParameterCount == 0)

}

private class ApiKeyServiceRefNotAvailable(cause: Throwable) extends ApiKeyService {

  override def validateToken(token: AuthorizationToken)(
      implicit requestId: RequestId
  ): Task[ApiKeyValidationResult] = Task.raiseError(notAvailableError)

  override def findApiKeys(ids: UniqueNonEmptyList[ApiKeyId])(
      implicit requestId: RequestId
  ): Task[Map[ApiKeyId, StoredApiKey]] = Task.raiseError(notAvailableError)

  private def notAvailableError =
    new Exception("ApiKey Service Ref is not available. Please report the issue!", cause)

}

private object ApiKeyServiceRef {
  private val bridge = "org.elasticsearch.plugins.ApiKeyServiceBridge"

  def getInstance: Try[AnyRef] =
    loadBridgeClass()
      .map(c => onClass(c).call("get").get[AnyRef])

  private def loadBridgeClass(): Try[Class[_]] =
    classLoaderCandidates.view.flatMap { classLoader =>
      Try(Class.forName(bridge, false, classLoader)).toOption
    }.headOption match {
      case Some(classLoader) => Success(classLoader)
      case None              => Failure(new IllegalStateException(s"Cannot load $bridge class"))
    }

  private def classLoaderCandidates: List[ClassLoader] = AccessControllerHelper.doPrivileged {
    List(
      Option(Thread.currentThread().getContextClassLoader),
      Option(this.getClass.getClassLoader),
      Option(this.getClass.getClassLoader).flatMap(c => Option(c.getParent)),
      Option(ClassLoader.getSystemClassLoader),
      Option(ClassLoader.getPlatformClassLoader)
    ).flatten.distinct
  }

}
