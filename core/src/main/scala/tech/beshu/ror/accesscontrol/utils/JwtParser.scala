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

import cats.implicits.*
import com.nimbusds.jose.crypto.{ECDSAVerifier, MACVerifier, RSASSAVerifier}
import com.nimbusds.jose.util.{Base64URL, JSONObjectUtils}
import com.nimbusds.jose.{Header, JWEHeader, JWSObject, JWSVerifier}
import tech.beshu.ror.accesscontrol.domain.Jwt
import tech.beshu.ror.accesscontrol.utils.JwtParser.ParsingError
import tech.beshu.ror.utils.RequestIdAwareLogging

import java.security.PublicKey
import java.security.interfaces.{ECPublicKey, RSAPublicKey}
import java.time.Instant
import scala.jdk.CollectionConverters.*
import scala.util.Try

/**
 * Reads the claims of a compact JWS. The parser accepts only a JSON claims payload, and it rejects a token
 * after its `exp` time or before its `nbf` time. It rejects a JWE and a token with a `zip` header.
 * Instances are immutable and thread-safe.
 */
sealed trait JwtParser {
  def parse(token: String): Either[ParsingError, Jwt.Payload]

  // The error of a key that cannot verify any token, for example a HMAC key with less than 256 bits.
  def keyError: Option[ParsingError]
}

object JwtParser extends RequestIdAwareLogging {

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

  /**
   * Logs the key error of the parser at ERROR. Without it, a wrong key shows only as a DEBUG line on each request.
   */
  def withKeyErrorLogged(definitionDescription: String)(parser: JwtParser): JwtParser = {
    parser.keyError.foreach { error =>
      noRequestIdLogger.error(s"$definitionDescription rejects every token. ${error.message}")
    }
    parser
  }

  private final class SignatureVerifyingParser(verifier: Either[ParsingError, JWSVerifier]) extends JwtParser {

    override val keyError: Option[ParsingError] = verifier.left.toOption

    override def parse(token: String): Either[ParsingError, Jwt.Payload] = for {
      jwsVerifier <- verifier
      jws <- attempt("Malformed JWS")(JWSObject.parse(token))
      _ <- rejectCompression(jws.getHeader)
      isSignatureValid <- attempt("Cannot verify the JWT signature")(jws.verify(jwsVerifier))
      _ <- Either.cond(isSignatureValid, (), ParsingError("The JWT signature is not valid"))
      payload <- payloadFrom(Option(jws.getPayload.toJSONObject))
    } yield payload

  }

  private final class SignatureIgnoringParser extends JwtParser {

    override val keyError: Option[ParsingError] = None

    override def parse(token: String): Either[ParsingError, Jwt.Payload] = token.split("\\.").toList match {
      case header :: payload :: _ =>
        for {
          parsedHeader <- attempt("Malformed JWT header")(Header.parse(new Base64URL(header)))
          _ <- parsedHeader match {
            case _: JWEHeader => Left(ParsingError("An encrypted JWT (JWE) is not supported"))
            case _            => Right(())
          }
          _ <- rejectCompression(parsedHeader)
          payloadJson <- attempt("Malformed JWT payload")(
            JSONObjectUtils.parse(new Base64URL(payload).decodeToString())
          )
          jwtPayload <- payloadFrom(Option(payloadJson))
        } yield jwtPayload
      case _ =>
        Left(ParsingError("The JWT does not have a header and a payload part"))
    }

  }

  // A JWS has no compression in RFC 7515. The payload is not decompressed, so a token with a `zip` header is rejected.
  private def rejectCompression(header: Header): Either[ParsingError, Unit] =
    Either.cond(
      !header.getIncludedParams.contains("zip"),
      (),
      ParsingError("A compressed JWT (a 'zip' header) is not supported")
    )

  private def payloadFrom(payloadJson: Option[java.util.Map[String, AnyRef]]): Either[ParsingError, Jwt.Payload] =
    for {
      json <- payloadJson.toRight(ParsingError("The JWT payload is not a JSON object"))
      _ <- stringClaimNames.traverse(validateStringClaim(json, _))
      _ <- validateAudienceClaim(json)
      expiration <- dateClaim(json, "exp")
      notBefore <- dateClaim(json, "nbf")
      issuedAt <- dateClaim(json, "iat")
      _ <- validateTimeClaims(expiration, notBefore, Instant.now())
      dates = List("exp" -> expiration, "nbf" -> notBefore, "iat" -> issuedAt)
    } yield Jwt.Payload(Jwt.Claims(withDatesAsEpochSeconds(withNumbersAsInOrgJson(withAudienceAsList(json)), dates)))

  private val stringClaimNames = List("iss", "sub", "jti")

  // `aud` is always a list of unique strings, also when the token holds one string. So `user_claim: aud` never
  // selects an identity, and `@{jwt:aud}` is always a collection.
  // The claims keep the number types of the org.json parser: Integer in the int range, Long above it, BigDecimal for a
  // fraction. ClaimsOps reads only a Long as a group ID or a variable value, so an int-range number gives no value.
  private def withNumbersAsInOrgJson(json: java.util.Map[String, AnyRef]): java.util.Map[String, AnyRef] = {
    val claims = new java.util.LinkedHashMap[String, AnyRef]()
    json.forEach((name, value) => claims.put(name, orgJsonValue(value)))
    claims
  }

  private def orgJsonValue(value: AnyRef): AnyRef = value match {
    case number: java.lang.Long if number.longValue().isValidInt => Integer.valueOf(number.intValue())
    case number: java.lang.Double                                => java.math.BigDecimal.valueOf(number.doubleValue())
    case values: java.util.List[?]                               =>
      val converted = new java.util.ArrayList[AnyRef]()
      values.forEach(item => converted.add(orgJsonValue(item.asInstanceOf[AnyRef])))
      converted
    case values: java.util.Map[?, ?] =>
      val converted = new java.util.LinkedHashMap[String, AnyRef]()
      values.forEach((name, item) => converted.put(name.toString, orgJsonValue(item.asInstanceOf[AnyRef])))
      converted
    case other => other
  }

  // A date claim is always a Long of epoch seconds, also when the token holds a string or an int-range number.
  private def withDatesAsEpochSeconds(
      json: java.util.Map[String, AnyRef],
      dates: List[(String, Option[Instant])]
  ): java.util.Map[String, AnyRef] = {
    val claims = new java.util.LinkedHashMap[String, AnyRef](json)
    dates.foreach {
      case (name, Some(date)) => claims.put(name, java.lang.Long.valueOf(date.getEpochSecond))
      case (name, None)       => claims.remove(name)
    }
    claims
  }

  private def withAudienceAsList(json: java.util.Map[String, AnyRef]): java.util.Map[String, AnyRef] = {
    val claims = new java.util.LinkedHashMap[String, AnyRef](json)
    presentClaim(json, "aud") match {
      case Some(audience: String)                   => claims.put("aud", java.util.List.of(audience))
      case Some(audiences: java.util.Collection[?]) => claims.put("aud", audiences.asScala.toList.distinct.asJava)
      case _                                        => claims.remove("aud")
    }
    claims
  }

  // A date claim holds seconds since the epoch: a JSON number, a string with an integer, or an ISO-8601 UTC string.
  private val isoUtcDateTime = """\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d+)?Z""".r

  private def validateStringClaim(json: java.util.Map[String, AnyRef], name: String): Either[ParsingError, Unit] =
    presentClaim(json, name) match {
      case None | Some(_: String) => Right(())
      case Some(_)                => Left(ParsingError(s"The JWT claim '$name' is not a string"))
    }

  private def validateAudienceClaim(json: java.util.Map[String, AnyRef]): Either[ParsingError, Unit] =
    presentClaim(json, "aud") match {
      case None | Some(_: String)                                                                 => Right(())
      case Some(values: java.util.Collection[?]) if values.asScala.forall(_.isInstanceOf[String]) => Right(())
      case Some(_) => Left(ParsingError("The JWT claim 'aud' is not a string or an array of strings"))
    }

  private def dateClaim(json: java.util.Map[String, AnyRef], name: String): Either[ParsingError, Option[Instant]] =
    presentClaim(json, name) match {
      case None        => Right(None)
      case Some(value) => instantFrom(value).map(Some(_)).toRight(ParsingError(s"The JWT claim '$name' is not a date"))
    }

  private def instantFrom(value: AnyRef): Option[Instant] = value match {
    case seconds: java.lang.Number => instantFromEpochSeconds(seconds.longValue())
    case text: String              =>
      text.toLongOption match {
        case Some(seconds)                        => instantFromEpochSeconds(seconds)
        case None if isoUtcDateTime.matches(text) => Try(Instant.parse(text)).toOption
        case None                                 => None
      }
    case _ => None
  }

  private def instantFromEpochSeconds(seconds: Long): Option[Instant] = Try(Instant.ofEpochSecond(seconds)).toOption

  // A null value, a blank string, an empty array and an empty object count as an absent claim.
  private def presentClaim(json: java.util.Map[String, AnyRef], name: String): Option[AnyRef] =
    Option(json.get(name)).filter {
      case text: String                    => !text.isBlank
      case values: java.util.Collection[?] => !values.isEmpty
      case values: java.util.Map[?, ?]     => !values.isEmpty
      case _                               => true
    }

  // No clock skew is allowed: a token is valid from its `nbf` time up to and including its `exp` time.
  private def validateTimeClaims(
      expiration: Option[Instant],
      notBefore: Option[Instant],
      now: Instant
  ): Either[ParsingError, Unit] =
    (expiration.filter(now.isAfter), notBefore.filter(now.isBefore)) match {
      case (Some(exp), _) => Left(ParsingError(s"The JWT expired at ${exp.toString}"))
      case (_, Some(nbf)) => Left(ParsingError(s"The JWT is not valid before ${nbf.toString}"))
      case (None, None)   => Right(())
    }

  private def attempt[A](errorPrefix: String)(action: => A): Either[ParsingError, A] =
    Try(action).toEither.left.map(ex => ParsingError(s"$errorPrefix: ${ex.getClass.getSimpleName} ${ex.getMessage}"))

}
