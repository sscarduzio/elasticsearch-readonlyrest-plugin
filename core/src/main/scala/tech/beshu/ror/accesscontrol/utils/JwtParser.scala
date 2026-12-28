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
package tech.beshu.ror.accesscontrol.utils

import com.nimbusds.jose.crypto.{ECDSAVerifier, MACVerifier, RSASSAVerifier}
import com.nimbusds.jose.util.{Base64URL, JSONObjectUtils}
import com.nimbusds.jose.{Header, JWEHeader, JWSObject, JWSVerifier}
import com.nimbusds.jwt.JWTClaimsSet
import tech.beshu.ror.accesscontrol.domain.Jwt
import tech.beshu.ror.accesscontrol.utils.JwtParser.ParsingError

import java.security.PublicKey
import java.security.interfaces.{ECPublicKey, RSAPublicKey}
import java.time.Instant
import scala.util.Try

/**
 * Reads the claims of a compact JWS. The parser accepts only a JSON claims payload, and it rejects a token
 * after its `exp` time or before its `nbf` time. It does not decrypt a JWE and it does not decompress a payload.
 * Instances are immutable and thread-safe.
 */
sealed trait JwtParser {
  def parse(token: String): Either[ParsingError, Jwt.Payload]
}

object JwtParser {

  final case class ParsingError(message: String)

  // RFC 7518, section 3.3: a key for an RS* or PS* algorithm has a size of 2048 bits or more.
  private val minRsaKeySizeInBits = 2048

  def hmac(key: Array[Byte]): JwtParser =
    new SignatureVerifyingParser(attempt("Invalid HMAC key")(new MACVerifier(key)))

  def rsa(key: PublicKey): JwtParser = new SignatureVerifyingParser(key match {
    case rsaKey: RSAPublicKey if rsaKey.getModulus.bitLength() >= minRsaKeySizeInBits =>
      attempt("Invalid RSA key")(new RSASSAVerifier(rsaKey))
    case rsaKey: RSAPublicKey =>
      Left(
        ParsingError(
          s"The RSA key size is ${rsaKey.getModulus.bitLength()} bits. A JWT RSA key must have $minRsaKeySizeInBits bits or more."
        )
      )
    case other =>
      Left(ParsingError(s"Expected an RSA public key, but the key algorithm is ${other.getAlgorithm}"))
  })

  def ec(key: PublicKey): JwtParser = new SignatureVerifyingParser(key match {
    case ecKey: ECPublicKey => attempt("Invalid EC key")(new ECDSAVerifier(ecKey))
    case other => Left(ParsingError(s"Expected an EC public key, but the key algorithm is ${other.getAlgorithm}"))
  })

  /**
   * Reads the claims and ignores the signature. Use it only when an external service validates the token.
   */
  val withoutSignatureCheck: JwtParser = new SignatureIgnoringParser

  private final class SignatureVerifyingParser(verifier: Either[ParsingError, JWSVerifier]) extends JwtParser {

    override def parse(token: String): Either[ParsingError, Jwt.Payload] = for {
      jwsVerifier <- verifier
      jws <- attempt("Malformed JWS")(JWSObject.parse(token))
      isSignatureValid <- attempt("Cannot verify the JWT signature")(jws.verify(jwsVerifier))
      _ <- Either.cond(isSignatureValid, (), ParsingError("The JWT signature is not valid"))
      payload <- payloadFrom(Option(jws.getPayload.toJSONObject))
    } yield payload

  }

  private final class SignatureIgnoringParser extends JwtParser {

    override def parse(token: String): Either[ParsingError, Jwt.Payload] = token.split("\\.").toList match {
      case header :: payload :: _ =>
        for {
          parsedHeader <- attempt("Malformed JWT header")(Header.parse(new Base64URL(header)))
          _ <- parsedHeader match {
            case _: JWEHeader => Left(ParsingError("An encrypted JWT (JWE) is not supported"))
            case _            => Right(())
          }
          payloadJson <- attempt("Malformed JWT payload")(
            JSONObjectUtils.parse(new Base64URL(payload).decodeToString())
          )
          jwtPayload <- payloadFrom(Option(payloadJson))
        } yield jwtPayload
      case _ =>
        Left(ParsingError("The JWT does not have a header and a payload part"))
    }

  }

  private def payloadFrom(payloadJson: Option[java.util.Map[String, AnyRef]]): Either[ParsingError, Jwt.Payload] =
    for {
      json <- payloadJson.toRight(ParsingError("The JWT payload is not a JSON object"))
      claimsSet <- attempt("Invalid JWT claims")(JWTClaimsSet.parse(json))
      _ <- validateTimeClaims(claimsSet, Instant.now())
    } yield Jwt.Payload(Jwt.Claims(json))

  // No clock skew is allowed: a token is valid from its `nbf` time up to and including its `exp` time.
  private def validateTimeClaims(claimsSet: JWTClaimsSet, now: Instant): Either[ParsingError, Unit] = {
    val expiration = Option(claimsSet.getExpirationTime).map(_.toInstant).filter(now.isAfter)
    val notBefore = Option(claimsSet.getNotBeforeTime).map(_.toInstant).filter(now.isBefore)
    (expiration, notBefore) match {
      case (Some(exp), _) => Left(ParsingError(s"The JWT expired at ${exp.toString}"))
      case (_, Some(nbf)) => Left(ParsingError(s"The JWT is not valid before ${nbf.toString}"))
      case (None, None)   => Right(())
    }
  }

  private def attempt[A](errorPrefix: String)(action: => A): Either[ParsingError, A] =
    Try(action).toEither.left.map(ex => ParsingError(s"$errorPrefix: ${ex.getClass.getSimpleName} ${ex.getMessage}"))

}
