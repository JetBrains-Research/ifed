package org.jetbrains.ifed.auth.agent

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jose.jwk.source.ImmutableJWKSet
import com.nimbusds.jose.proc.JWSVerificationKeySelector
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier
import com.nimbusds.jwt.proc.DefaultJWTProcessor
import com.nimbusds.jwt.proc.JWTProcessor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Date

private const val ISSUER = "https://lm.example.com"
private const val AUDIENCE = "ifed-assigner"
private const val AGENT_ID_CLAIM = "sub"

private fun newKey(): RSAKey =
  RSAKeyGenerator(2048).keyID("test-key-1").generate()

private fun makeProcessor(jwk: RSAKey): JWTProcessor<SecurityContext> {
  val source = ImmutableJWKSet<SecurityContext>(JWKSet(jwk.toPublicJWK()))
  val selector = JWSVerificationKeySelector<SecurityContext>(JWSAlgorithm.RS256, source)
  val verifier = DefaultJWTClaimsVerifier<SecurityContext>(
    AUDIENCE,
    JWTClaimsSet.Builder().issuer(ISSUER).build(),
    setOf("sub", "exp", "iat"),
  )
  return DefaultJWTProcessor<SecurityContext>().apply {
    jwsKeySelector = selector
    jwtClaimsSetVerifier = verifier
  }
}

private fun mintJwt(
  signer: RSAKey,
  issuer: String = ISSUER,
  audience: String = AUDIENCE,
  subject: String? = "agent-42",
  expiresInMs: Long = 60_000L,
  issuedAt: Date = Date(),
): String {
  val builder = JWTClaimsSet.Builder()
    .issuer(issuer)
    .audience(audience)
    .issueTime(issuedAt)
    .expirationTime(Date(System.currentTimeMillis() + expiresInMs))
  if (subject != null) builder.subject(subject)
  val claims = builder.build()
  val header = JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signer.keyID).build()
  val jwt = SignedJWT(header, claims)
  jwt.sign(RSASSASigner(signer))
  return jwt.serialize()
}

private fun newValidator(processor: JWTProcessor<SecurityContext>) =
  JwtValidator(processor, AGENT_ID_CLAIM, TokenCache(), 300_000L)

class JwtValidatorTest {
  @Test
  fun `valid jwt yields agent id`() {
    val key = newKey()
    val validator = newValidator(makeProcessor(key))
    val token = mintJwt(key)
    val result = validator.validate(token)
    assertTrue(result is JwtResult.Ok)
    assertEquals("agent-42", (result as JwtResult.Ok).agentId)
  }

  @Test
  fun `tampered signature is rejected`() {
    val key = newKey()
    val validator = newValidator(makeProcessor(key))
    val token = mintJwt(key)
    val tampered = token.dropLast(4) + "AAAA"
    val result = validator.validate(tampered)
    assertTrue(result is JwtResult.Err)
  }

  @Test
  fun `expired jwt is rejected`() {
    val key = newKey()
    val validator = newValidator(makeProcessor(key))
    // Nimbus default clock-skew tolerance is 60s; push exp well past that.
    val token = mintJwt(
      key,
      issuedAt = Date(System.currentTimeMillis() - 600_000L),
      expiresInMs = -300_000L,
    )
    val result = validator.validate(token)
    assertTrue(result is JwtResult.Err)
  }

  @Test
  fun `wrong issuer is rejected`() {
    val key = newKey()
    val validator = newValidator(makeProcessor(key))
    val token = mintJwt(key, issuer = "https://other.example.com")
    val result = validator.validate(token)
    assertTrue(result is JwtResult.Err)
  }

  @Test
  fun `wrong audience is rejected`() {
    val key = newKey()
    val validator = newValidator(makeProcessor(key))
    val token = mintJwt(key, audience = "other-service")
    val result = validator.validate(token)
    assertTrue(result is JwtResult.Err)
  }

  @Test
  fun `missing subject is rejected`() {
    val key = newKey()
    val validator = newValidator(makeProcessor(key))
    val token = mintJwt(key, subject = null)
    val result = validator.validate(token)
    assertTrue(result is JwtResult.Err)
  }

  @Test
  fun `signed by unknown key is rejected`() {
    val keyA = newKey()
    val keyB = newKey()
    val validator = newValidator(makeProcessor(keyA))
    val token = mintJwt(keyB)
    val result = validator.validate(token)
    assertTrue(result is JwtResult.Err)
  }

  @Test
  fun `valid token is cached on second validation`() {
    val key = newKey()
    val cache = TokenCache()
    val validator = JwtValidator(makeProcessor(key), AGENT_ID_CLAIM, cache, 300_000L)
    val token = mintJwt(key)
    assertTrue(validator.validate(token) is JwtResult.Ok)
    assertNotNull(cache.get(token))
    assertTrue(validator.validate(token) is JwtResult.Ok)
  }
}

class HelperTest {
  @Test
  fun `looksLikeJwt detects 3-part dot strings`() {
    assertTrue(looksLikeJwt("a.b.c"))
    assertTrue(looksLikeJwt("aaa.bbb.ccc"))
    assertFalse(looksLikeJwt("a.b"))
    assertFalse(looksLikeJwt("abc"))
    assertFalse(looksLikeJwt("a..c"))
    assertFalse(looksLikeJwt("a.b.c.d"))
  }

  @Test
  fun `extractBearer strips the prefix`() {
    assertEquals("xyz", extractBearer("Bearer xyz"))
    assertEquals("xyz", extractBearer("bearer xyz"))
    assertEquals("xyz", extractBearer("Bearer  xyz "))
    assertNull(extractBearer(null))
    assertNull(extractBearer(""))
    assertNull(extractBearer("Bearer "))
    assertNull(extractBearer("Token xyz"))
  }

  @Test
  fun `deriveApiKeyAgentId is stable and prefixed`() {
    val a = deriveApiKeyAgentId("AIzaTestKey1234567890")
    val b = deriveApiKeyAgentId("AIzaTestKey1234567890")
    assertEquals(a, b)
    assertTrue(a.startsWith("apikey:"))
    assertEquals(7 + 16, a.length)
  }

  @Test
  fun `TokenCache expires entries`() {
    val cache = TokenCache()
    val now = System.currentTimeMillis()
    cache.put("t1", "agent-1", now + 50)
    assertEquals("agent-1", cache.get("t1"))
    Thread.sleep(80)
    assertNull(cache.get("t1"))
  }

  @Test
  fun `ApiKeyCache expires entries`() {
    val cache = ApiKeyCache(50)
    cache.put("k1")
    assertEquals(true, cache.isValid("k1"))
    Thread.sleep(80)
    assertNull(cache.isValid("k1"))
  }
}
