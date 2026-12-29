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
package tech.beshu.ror.utils.misc

import cats.data.NonEmptyList
import com.nimbusds.jose.crypto.{ECDSASigner, MACSigner, RSASSASigner}
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.{JWSAlgorithm, JWSHeader, JWSObject, JWSSigner, Payload, PlainObject}
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import tech.beshu.ror.utils.misc.JwtUtils.Jwt.Secret

import java.nio.charset.StandardCharsets.UTF_8
import java.security.interfaces.{ECPrivateKey, RSAPrivateKey}
import scala.jdk.CollectionConverters.*
import scala.language.implicitConversions

object JwtUtils {

  final case class Jwt(secret: Secret, claims: Iterable[Claim]) {

    def stringify(): String = {
      val payload = new Payload(defaultClaims())
      secret match {
        case Secret.NotPresent           => new PlainObject(payload).serialize()
        case Secret.Key(value)           => Jwt.sign(payload, Jwt.signerFor(value))
        case Secret.KeyWithAlg(alg, key) => Jwt.sign(payload, (new MACSigner(key.getBytes(UTF_8)), alg))
      }
    }

    def defaultClaims(): java.util.Map[String, AnyRef] = {
      val initialClaimsMap = Map[String, AnyRef]("sub" -> "test")
      claims
        .foldLeft(initialClaimsMap) { case (acc, claim) =>
          val claimValue = claim.name.tail match {
            case Nil          => claim.value
            case nonEmptyTail => claimValueFrom(nonEmptyTail, claim.value)
          }
          acc + (claim.name.head.value -> claimValue)
        }
        .asJava
    }

    private def claimValueFrom(notEmptyTailOfClaimKeys: List[ClaimKey], value: AnyRef) = {
      val reversedListOfClaimKeys = notEmptyTailOfClaimKeys.reverse
      val theDeepestElement: AnyRef = Map(reversedListOfClaimKeys.head.value -> value).asJava
      val claimValue = reversedListOfClaimKeys.tail.foldLeft(theDeepestElement) { case (innerElement, claimKey) =>
        Map(claimKey.value -> innerElement).asJava
      }
      claimValue
    }

  }

  object Jwt {

    private def sign(payload: Payload, signerWithAlgorithm: (JWSSigner, JWSAlgorithm)): String = {
      val (signer, algorithm) = signerWithAlgorithm
      val jws = new JWSObject(new JWSHeader(algorithm), payload)
      jws.sign(signer)
      jws.serialize()
    }

    // The key selects the algorithm. A HMAC key selects the strongest algorithm that its length allows.
    private def signerFor(key: java.security.Key): (JWSSigner, JWSAlgorithm) = key match {
      case secretKey: SecretKey =>
        val algorithm = secretKey.getEncoded.length match {
          case length if length >= 64 => JWSAlgorithm.HS512
          case length if length >= 48 => JWSAlgorithm.HS384
          case _                      => JWSAlgorithm.HS256
        }
        (new MACSigner(secretKey), algorithm)
      case rsaKey: RSAPrivateKey =>
        (new RSASSASigner(rsaKey), JWSAlgorithm.RS256)
      case ecKey: ECPrivateKey =>
        val algorithm = Curve.forECParameterSpec(ecKey.getParams) match {
          case Curve.P_384 => JWSAlgorithm.ES384
          case Curve.P_521 => JWSAlgorithm.ES512
          case _           => JWSAlgorithm.ES256
        }
        (new ECDSASigner(ecKey), algorithm)
      case other =>
        throw new IllegalArgumentException(s"Unsupported signing key: ${other.getAlgorithm}")
    }

    sealed trait Secret

    object Secret {
      case object NotPresent extends Secret
      final case class Key(value: java.security.Key) extends Secret
      final case class KeyWithAlg(alg: JWSAlgorithm, key: String) extends Secret
    }

    def apply(secret: java.security.Key, claims: Iterable[Claim]): Jwt =
      new Jwt(Secret.Key(secret), claims)
    def apply(algorithm: JWSAlgorithm, key: String, claims: Iterable[Claim]): Jwt =
      new Jwt(Secret.KeyWithAlg(algorithm, key), claims)
    def apply(claims: Iterable[Claim]): Jwt =
      new Jwt(Secret.NotPresent, claims)
  }

  def hmacKey(bytes: Array[Byte]): SecretKey = new SecretKeySpec(bytes, "HmacSHA256")

  final case class Claim(name: NonEmptyList[ClaimKey], value: AnyRef)
  final case class ClaimKey(value: String) extends AnyVal

  implicit class NonEmptyListOfClaimKeysOps[T](val list: T)(
      implicit f: T => NonEmptyList[ClaimKey]
  ) {
    def :=(value: String): Claim = Claim(list, value)

    def :=(value: Long): Claim = Claim(list, java.lang.Long.valueOf(value))

    def :=(value: List[String]): Claim = Claim(list, value.asJava)

    def :->(nextKey: ClaimKey): NonEmptyList[ClaimKey] = list :+ nextKey
  }

  implicit class ClaimKeyOps[T](key: T)(
      implicit f: T => ClaimKey
  ) {
    def :=(value: String): Claim = Claim(NonEmptyList.one(key), value)

    def :=(value: Long): Claim = Claim(NonEmptyList.one(key), java.lang.Long.valueOf(value))

    def :=(value: List[String]): Claim = Claim(NonEmptyList.one(key), value.asJava)

    def :->(nextKey: ClaimKey): NonEmptyList[ClaimKey] = NonEmptyList.of(key, nextKey)
  }

  implicit def string2ClaimKey(value: String): ClaimKey = ClaimKey(value)

  private implicit def a2B[A, B](value: A)(
      implicit f: A => B
  ): B = f(value)

}
