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
package tech.beshu.ror.unit.utils

import cats.data.NonEmptyList
import com.nimbusds.jose.*
import com.nimbusds.jose.crypto.{ECDSASigner, MACSigner, RSAEncrypter, RSASSASigner}
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.util.DeflateUtils
import com.nimbusds.jwt.{JWTClaimsSet, PlainJWT}
import eu.timepit.refined.types.string.NonEmptyString
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.scalatest.EitherValues
import org.scalatest.matchers.should.Matchers.*
import org.scalatest.wordspec.AnyWordSpec
import tech.beshu.ror.accesscontrol.domain.{Jwt, RequestId, User}
import tech.beshu.ror.accesscontrol.utils.ClaimsOps.{ClaimSearchResult, CustomClaimValue, toClaimsOps}
import tech.beshu.ror.accesscontrol.utils.JwtParser
import tech.beshu.ror.utils.json.JsonPath

import java.nio.charset.StandardCharsets.UTF_8
import java.security.interfaces.RSAPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.{KeyPair, KeyPairGenerator}
import java.util.{Base64, Date}
import scala.jdk.CollectionConverters.*

class JwtParserTests extends AnyWordSpec with EitherValues {

  private val hmacKey = Array.fill[Byte](32)(1)
  private val hmac512Key = Array.fill[Byte](64)(2)
  private val rsaKeyPair = keyPair("RSA", _.initialize(2048))
  private val otherRsaKeyPair = keyPair("RSA", _.initialize(2048))
  private val ecKeyPair = keyPair("EC", _.initialize(new ECGenParameterSpec("secp256r1")))
  private val ecP384KeyPair = keyPair("EC", _.initialize(new ECGenParameterSpec("secp384r1")))

  "A HMAC JWT parser" should {
    "read the claims of a token signed with the key" in {
      val token = hmacToken(hmacKey)
      JwtParser.hmac(hmacKey).parse(token).value.claims.value.get("sub") should be("user1")
    }
    "read the claims of a HS256 token signed with a 512-bit key" in {
      val token = hmacToken(hmac512Key, JWSAlgorithm.HS256)
      JwtParser.hmac(hmac512Key).parse(token).isRight should be(true)
    }
    "read the claims of a HS512 token" in {
      val token = hmacToken(hmac512Key, JWSAlgorithm.HS512)
      JwtParser.hmac(hmac512Key).parse(token).isRight should be(true)
    }
    "reject a token signed with another key" in {
      val token = hmacToken(hmac512Key)
      JwtParser.hmac(hmacKey).parse(token).isLeft should be(true)
    }
    "reject a token with a changed payload" in {
      val token = hmacToken(hmacKey)
      val Array(header, _, signature) = token.split("\\.")
      JwtParser.hmac(hmacKey).parse(s"$header.${encode("""{"sub":"admin"}""")}.$signature").isLeft should be(true)
    }
    "reject every token when the key has less than 256 bits" in {
      val weakKey = Array.fill[Byte](16)(1)
      // MACSigner refuses a weak key, so the JCA signs the token. Only the key check can reject it.
      val signingInput = s"${encode("""{"alg":"HS256"}""")}.${encode("""{"sub":"user1"}""")}"
      val mac = Mac.getInstance("HmacSHA256")
      mac.init(new SecretKeySpec(weakKey, "HmacSHA256"))
      val token =
        s"$signingInput.${Base64.getUrlEncoder.withoutPadding().encodeToString(mac.doFinal(signingInput.getBytes(UTF_8)))}"
      JwtParser.hmac(weakKey).parse(token).left.value.message should include("Invalid HMAC key")
    }
    "report a key error only for a key with less than 256 bits" in {
      JwtParser.hmac(Array.fill[Byte](16)(1)).keyError.map(_.message).getOrElse("") should include("Invalid HMAC key")
      JwtParser.hmac(hmacKey).keyError should be(None)
    }
    "reject an unsigned token" in {
      val token = new PlainJWT(userClaims).serialize()
      JwtParser.hmac(hmacKey).parse(token).isLeft should be(true)
    }
    "reject an expired token" in {
      val token = hmacToken(hmacKey, claims = userClaims(_.expirationTime(new Date(System.currentTimeMillis() - 1000))))
      JwtParser.hmac(hmacKey).parse(token).isLeft should be(true)
    }
    "read the claims of a token that is not expired" in {
      val token =
        hmacToken(hmacKey, claims = userClaims(_.expirationTime(new Date(System.currentTimeMillis() + 60000))))
      JwtParser.hmac(hmacKey).parse(token).isRight should be(true)
    }
    "reject a token before its 'nbf' time" in {
      val token = hmacToken(hmacKey, claims = userClaims(_.notBeforeTime(new Date(System.currentTimeMillis() + 60000))))
      JwtParser.hmac(hmacKey).parse(token).isLeft should be(true)
    }
    List(
      """{"exp":4102444800}""",
      """{"exp":4102444800.5}""",
      """{"exp":"4102444800"}""",
      """{"exp":"+4102444800"}""",
      """{"exp":"2099-01-01T00:00:00Z"}""",
      """{"exp":"2099-01-01T00:00:00.123Z"}""",
      """{"nbf":"1000"}""",
      """{"nbf":"2000-01-01T00:00:00Z"}""",
      """{"iat":"2025-01-01T00:00:00Z"}""",
      """{"iat":-1}""",
      """{"exp":null}""",
      """{"exp":""}""",
      """{"exp":" "}""",
      """{"exp":[]}""",
      """{"exp":{}}""",
      """{"sub":"user1"}""",
      """{"sub":""}""",
      """{"sub":{}}""",
      """{"iss":"issuer","jti":"id"}""",
      """{"aud":"audience"}""",
      """{"aud":["audience1","audience2"]}""",
      """{"aud":[]}"""
    ).foreach { claims =>
      s"read the claims of a token with the claims $claims" in {
        JwtParser.hmac(hmacKey).parse(hmacToken(hmacKey, claims)).isRight should be(true)
      }
    }
    List(
      """{"exp":"1000"}""",
      """{"exp":"2000-01-01T00:00:00Z"}""",
      """{"nbf":"4102444800"}""",
      """{"nbf":"2099-01-01T00:00:00Z"}""",
      """{"exp":"tomorrow"}""",
      """{"exp":"2099-01-01T00:00:00+02:00"}""",
      """{"exp":"2099-01-01T00:00:00"}""",
      """{"exp":"2099-01-01"}""",
      """{"exp":" 4102444800"}""",
      """{"exp":"1e10"}""",
      """{"exp":"9223372036854775807"}""",
      """{"exp":true}""",
      """{"exp":[4102444800]}""",
      """{"iat":"garbage"}""",
      """{"sub":123}""",
      """{"sub":["user1"]}""",
      """{"iss":true}""",
      """{"jti":5}""",
      """{"aud":123}""",
      """{"aud":["audience",1]}""",
      """{"aud":[null]}"""
    ).foreach { claims =>
      s"reject a token with the claims $claims" in {
        JwtParser.hmac(hmacKey).parse(hmacToken(hmacKey, claims)).isLeft should be(true)
      }
    }
    "reject a correctly signed token with a 'zip' header and a plain JSON payload" in {
      val header = new JWSHeader.Builder(JWSAlgorithm.HS256).customParam("zip", "DEF").build()
      val jws = new JWSObject(header, new Payload(userClaims.toJSONObject))
      jws.sign(new MACSigner(hmacKey))
      JwtParser.hmac(hmacKey).parse(jws.serialize()).left.value.message should include("'zip' header")
    }
    "reject a token with a compressed payload" in {
      val header = new JWSHeader.Builder(JWSAlgorithm.HS256).customParam("zip", "DEF").build()
      val jws = new JWSObject(header, new Payload(DeflateUtils.compress(userClaims.toString.getBytes(UTF_8))))
      jws.sign(new MACSigner(hmacKey))
      val token = jws.serialize()
      JwtParser.hmac(hmacKey).parse(token).isLeft should be(true)
    }
  }

  "A RSA JWT parser" should {
    "read the claims of a RS256 token" in {
      val token = rsaToken(rsaKeyPair, JWSAlgorithm.RS256)
      JwtParser.rsa(rsaKeyPair.getPublic).parse(token).isRight should be(true)
    }
    "read the claims of a PS512 token" in {
      val token = rsaToken(rsaKeyPair, JWSAlgorithm.PS512)
      JwtParser.rsa(rsaKeyPair.getPublic).parse(token).isRight should be(true)
    }
    "reject a token signed with another key" in {
      val token = rsaToken(otherRsaKeyPair)
      JwtParser.rsa(rsaKeyPair.getPublic).parse(token).isLeft should be(true)
    }
    "reject a HS256 token" in {
      val token = hmacToken(hmacKey)
      JwtParser.rsa(rsaKeyPair.getPublic).parse(token).isLeft should be(true)
    }
    "reject every token when the key has less than 2048 bits" in {
      val weakKeyPair = keyPair("RSA", _.initialize(1024))
      val signer = java.security.Signature.getInstance("SHA256withRSA")
      val signingInput = s"${encode("""{"alg":"RS256"}""")}.${encode("""{"sub":"user1"}""")}"
      signer.initSign(weakKeyPair.getPrivate)
      signer.update(signingInput.getBytes(UTF_8))
      val token = s"$signingInput.${Base64.getUrlEncoder.withoutPadding().encodeToString(signer.sign())}"
      JwtParser.rsa(weakKeyPair.getPublic).parse(token).isLeft should be(true)
    }
    "report a key error only for a key with less than 2048 bits" in {
      JwtParser.rsa(keyPair("RSA", _.initialize(1024)).getPublic).keyError.map(_.message).getOrElse("") should include(
        "1024 bits"
      )
      JwtParser.rsa(rsaKeyPair.getPublic).keyError should be(None)
    }
    "reject a token when the key is not a RSA key" in {
      val token = ecToken(ecKeyPair, Curve.P_256, JWSAlgorithm.ES256)
      JwtParser.rsa(ecKeyPair.getPublic).parse(token).isLeft should be(true)
    }
    "reject an encrypted token (JWE) with a compressed payload" in {
      JwtParser.rsa(rsaKeyPair.getPublic).parse(compressedJwe).isLeft should be(true)
    }
  }

  "An EC JWT parser" should {
    "read the claims of a ES256 token" in {
      val token = ecToken(ecKeyPair, Curve.P_256, JWSAlgorithm.ES256)
      JwtParser.ec(ecKeyPair.getPublic).parse(token).isRight should be(true)
    }
    "reject a token signed with a key of another curve" in {
      val token = ecToken(ecP384KeyPair, Curve.P_384, JWSAlgorithm.ES384)
      JwtParser.ec(ecKeyPair.getPublic).parse(token).isLeft should be(true)
    }
    "reject a RS256 token" in {
      val token = rsaToken(rsaKeyPair)
      JwtParser.ec(ecKeyPair.getPublic).parse(token).isLeft should be(true)
    }
  }

  "A JWT parser without a signature check" should {
    "read the claims of an unsigned token" in {
      val token = new PlainJWT(userClaims).serialize()
      JwtParser.withoutSignatureCheck.parse(token).value.claims.value.get("sub") should be("user1")
    }
    "read the claims of a signed token and ignore the signature" in {
      val token = rsaToken(rsaKeyPair)
      val Array(header, payload, _) = token.split("\\.")
      JwtParser.withoutSignatureCheck.parse(s"$header.$payload.${encode("x")}").value.claims.value.get("sub") should be(
        "user1"
      )
    }
    "read the claims of a token without the signature part" in {
      val token = rsaToken(rsaKeyPair)
      val Array(header, payload, _) = token.split("\\.")
      JwtParser.withoutSignatureCheck.parse(s"$header.$payload").isRight should be(true)
    }
    "reject a token with a 'zip' header and a plain JSON payload" in {
      val token = s"${encode("""{"alg":"none","zip":"DEF"}""")}.${encode("""{"sub":"user1"}""")}."
      JwtParser.withoutSignatureCheck.parse(token).left.value.message should include("'zip' header")
    }
    "reject a token with a header without the 'alg' parameter" in {
      val token = s"${encode("""{"typ":"JWT"}""")}.${encode("""{"sub":"user1"}""")}."
      JwtParser.withoutSignatureCheck.parse(token).isLeft should be(true)
    }
    "reject a token with a payload that is not a JSON object" in {
      val token = s"${encode("""{"alg":"none"}""")}.${encode("user1")}."
      JwtParser.withoutSignatureCheck.parse(token).isLeft should be(true)
    }
    "reject a token with one part" in {
      JwtParser.withoutSignatureCheck.parse(encode("""{"alg":"none"}""")).isLeft should be(true)
    }
    "reject an expired token" in {
      val token = new PlainJWT(userClaims(_.expirationTime(new Date(System.currentTimeMillis() - 1000)))).serialize()
      JwtParser.withoutSignatureCheck.parse(token).isLeft should be(true)
    }
    "reject an encrypted token (JWE) with a compressed payload" in {
      JwtParser.withoutSignatureCheck.parse(compressedJwe).isLeft should be(true)
    }
  }

  "A JWT parser" should {
    "return the claims with the JSON types" in {
      val token = hmacToken(
        hmacKey,
        claims = new JWTClaimsSet.Builder()
          .claim("number", 7)
          .claim("numbers", List(1, 5000000000L).asJava)
          .claim("strings", List("a", "b").asJava)
          .claim("object", Map("key" -> "value").asJava)
          .claim("aud", "audience")
          .build()
      )
      val claims = JwtParser.hmac(hmacKey).parse(token).value.claims.value
      claims.get("number") should be(Integer.valueOf(7))
      claims.get("number").getClass should be(classOf[Integer])
      claims.get("numbers") should be(List[AnyRef](Integer.valueOf(1), java.lang.Long.valueOf(5000000000L)).asJava)
      claims.get("strings") should be(List("a", "b").asJava)
      claims.get("object") should be(Map("key" -> "value").asJava)
      claims.get("aud") should be(List("audience").asJava)
    }
    "return the audience as a list of unique strings" in {
      def audienceOf(claims: String) =
        JwtParser.hmac(hmacKey).parse(hmacToken(hmacKey, claims)).value.claims.value.get("aud")
      audienceOf("""{"aud":"audience"}""") should be(List("audience").asJava)
      audienceOf("""{"aud":["audience2","audience1","audience2"]}""") should be(List("audience2", "audience1").asJava)
      audienceOf("""{"aud":[]}""") should be(null)
      audienceOf("""{"aud":""}""") should be(null)
    }
    "return the numbers with the org.json types, also in nested values" in {
      val claims = JwtParser
        .hmac(hmacKey)
        .parse(hmacToken(hmacKey, """{"n":7,"big":5000000000,"d":1.5,"nested":{"ids":[1,{"id":-2}]}}"""))
        .value
        .claims
        .value
      claims.get("n") should be(Integer.valueOf(7))
      claims.get("n").getClass should be(classOf[Integer])
      claims.get("big") should be(java.lang.Long.valueOf(5000000000L))
      claims.get("big").getClass should be(classOf[java.lang.Long])
      claims.get("d") should be(new java.math.BigDecimal("1.5"))
      claims.get("d").getClass should be(classOf[java.math.BigDecimal])
      claims.get("nested") should be(
        Map[String, AnyRef](
          "ids" -> List[AnyRef](Integer.valueOf(1), Map[String, AnyRef]("id" -> Integer.valueOf(-2)).asJava).asJava
        ).asJava
      )
    }
    "return the date claims as Long epoch seconds" in {
      val claims = JwtParser
        .hmac(hmacKey)
        .parse(
          hmacToken(hmacKey, """{"exp":"4102444800","iat":1700000000,"nbf":"2000-01-01T00:00:00.500Z","jti":"id"}""")
        )
        .value
        .claims
        .value
      claims.get("exp") should be(java.lang.Long.valueOf(4102444800L))
      claims.get("iat") should be(java.lang.Long.valueOf(1700000000L))
      claims.get("iat").getClass should be(classOf[java.lang.Long])
      claims.get("nbf") should be(java.lang.Long.valueOf(946684800L))
      claims.get("nbf").getClass should be(classOf[java.lang.Long])
    }
    "leave out an empty date claim" in {
      val claims = JwtParser.hmac(hmacKey).parse(hmacToken(hmacKey, """{"exp":"","iat":[]}""")).value.claims.value
      claims.containsKey("exp") should be(false)
      claims.containsKey("iat") should be(false)
    }
    "not use an int-range number as a group ID or a variable value" in {
      implicit val requestId: RequestId = RequestId("test")
      val claims = JwtParser.hmac(hmacKey).parse(hmacToken(hmacKey, """{"ids":[1,5000000000,"g1"]}""")).value.claims
      val ids = Jwt.ClaimName(JsonPath("ids").get)
      claims.customClaim(ids) should be(
        ClaimSearchResult.Found(CustomClaimValue.CollectionValue(NonEmptyList.of("5000000000", "g1")))
      )
      claims.groupsClaim(ids, None) match {
        case ClaimSearchResult.Found(groups) => groups.toList.map(_.id.value.value) should be(List("5000000000", "g1"))
        case ClaimSearchResult.NotFound      => fail("Groups not found")
      }
    }
    "not select the audience as the user, but select its first item" in {
      val claims = JwtParser.hmac(hmacKey).parse(hmacToken(hmacKey, """{"aud":"audience"}""")).value.claims
      claims.userIdClaim(Jwt.ClaimName(JsonPath("aud").get)) should be(ClaimSearchResult.NotFound)
      claims.userIdClaim(Jwt.ClaimName(JsonPath("aud[0]").get)) should be(
        ClaimSearchResult.Found(User.Id(NonEmptyString.unsafeFrom("audience")))
      )
    }
  }

  private lazy val compressedJwe = {
    val header = new JWEHeader.Builder(JWEAlgorithm.RSA_OAEP_256, EncryptionMethod.A256GCM)
      .compressionAlgorithm(CompressionAlgorithm.DEF)
      .build()
    val jwe = new JWEObject(header, new Payload(new JWTClaimsSet.Builder().subject("A" * 1000000).build().toJSONObject))
    jwe.encrypt(new RSAEncrypter(rsaKeyPair.getPublic.asInstanceOf[RSAPublicKey]))
    jwe.serialize()
  }

  private lazy val userClaims: JWTClaimsSet = userClaims(identity)

  private def userClaims(modify: JWTClaimsSet.Builder => JWTClaimsSet.Builder): JWTClaimsSet =
    modify(new JWTClaimsSet.Builder().subject("user1")).build()

  private def hmacToken(
      key: Array[Byte],
      algorithm: JWSAlgorithm = JWSAlgorithm.HS256,
      claims: JWTClaimsSet = userClaims
  ): String =
    signedToken(new MACSigner(key), algorithm, claims)

  private def rsaToken(keyPair: KeyPair, algorithm: JWSAlgorithm = JWSAlgorithm.RS256): String =
    signedToken(new RSASSASigner(keyPair.getPrivate), algorithm, userClaims)

  private def ecToken(keyPair: KeyPair, curve: Curve, algorithm: JWSAlgorithm): String =
    signedToken(new ECDSASigner(keyPair.getPrivate, curve), algorithm, userClaims)

  private def hmacToken(key: Array[Byte], claimsJson: String): String = {
    val jws = new JWSObject(new JWSHeader(JWSAlgorithm.HS256), new Payload(claimsJson))
    jws.sign(new MACSigner(key))
    jws.serialize()
  }

  private def signedToken(signer: JWSSigner, algorithm: JWSAlgorithm, claims: JWTClaimsSet): String = {
    val jws = new JWSObject(new JWSHeader(algorithm), new Payload(claims.toJSONObject))
    jws.sign(signer)
    jws.serialize()
  }

  private def keyPair(algorithm: String, init: KeyPairGenerator => Unit): KeyPair = {
    val generator = KeyPairGenerator.getInstance(algorithm)
    init(generator)
    generator.generateKeyPair()
  }

  private def encode(value: String): String =
    Base64.getUrlEncoder.withoutPadding().encodeToString(value.getBytes(UTF_8))

}
