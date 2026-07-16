package org.jetbrains.ifed.auth.apikey

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.security.KeyPairGenerator
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionTokenServiceTest {
  private fun service(
    accessTtl: Duration = Duration.ofMinutes(60),
    refreshTtl: Duration = Duration.ofHours(24),
    domain: String = "jetbrains.com",
  ): SessionTokenService {
    val key = RSAKeyGenerator(2048).keyID("ifed-session-test").generate()
    return SessionTokenService(SessionConfig(key, accessTtl, refreshTtl, domain))
  }

  // --- minting / validation of our own session tokens ---

  @Test fun `minted access token validates`() {
    val svc = service()
    val session = svc.mint("user-1")
    assertTrue(svc.validateAccessToken(session.accessToken))
    assertEquals(Duration.ofMinutes(60).seconds, session.expiresInSeconds)
  }

  @Test fun `refresh token is not accepted as an access token and vice versa`() {
    val svc = service()
    val session = svc.mint("user-1")
    assertFalse(svc.validateAccessToken(session.refreshToken))
    assertNull(svc.validateRefreshToken(session.accessToken))
  }

  @Test fun `refresh token yields the same user id`() {
    val svc = service()
    val session = svc.mint("user-1")
    assertEquals("user-1", svc.validateRefreshToken(session.refreshToken))
  }

  @Test fun `tokens signed by a different key are rejected`() {
    val issuer = service()
    val attacker = service()
    val session = attacker.mint("user-1")
    assertFalse(issuer.validateAccessToken(session.accessToken))
    assertNull(issuer.validateRefreshToken(session.refreshToken))
  }

  @Test fun `expired access token is rejected`() {
    val svc = service(accessTtl = Duration.ofSeconds(-1))
    val session = svc.mint("user-1")
    assertFalse(svc.validateAccessToken(session.accessToken))
  }

  // --- signing-key parsing ---

  @Test fun `pkcs8 private-key PEM (openssl output) parses and can sign`() {
    // Reproduces the deployed key format: `openssl genrsa | openssl pkcs8 -topk8 -nocrypt`,
    // i.e. a lone PKCS#8 private key with no public-key/cert block, and confirms the JDK-based
    // parser (no BouncyCastle) yields a usable signing key end-to-end.
    val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    val b64 = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(kp.private.encoded)
    val pem = "-----BEGIN PRIVATE KEY-----\n$b64\n-----END PRIVATE KEY-----\n"

    val key = SessionConfig.parseSigningKey(pem)
    assertTrue(key.isPrivate)

    val svc = SessionTokenService(SessionConfig(key, Duration.ofMinutes(60), Duration.ofHours(24), "jetbrains.com"))
    val session = svc.mint("user-1")
    assertTrue(svc.validateAccessToken(session.accessToken))
  }

  @Test fun `jwk json signing key parses`() {
    val jwk = RSAKeyGenerator(2048).keyID("k1").generate().toJSONString()
    val key = SessionConfig.parseSigningKey(jwk)
    assertTrue(key.isPrivate)
  }

  // --- employee gate + identity resolution (unit, from claims) ---

  private fun claims(vararg pairs: Pair<String, String>): JWTClaimsSet =
    JWTClaimsSet.Builder().apply { pairs.forEach { (k, v) -> claim(k, v) } }.build()

  @Test fun `employee email gate is case-insensitive and domain-anchored`() {
    assertTrue(isEmployeeEmail("Dev@JetBrains.com", "jetbrains.com"))
    assertTrue(isEmployeeEmail("dev@jetbrains.com", "jetbrains.com"))
    assertFalse(isEmployeeEmail("dev@gmail.com", "jetbrains.com"))
    assertFalse(isEmployeeEmail("dev@notjetbrains.com", "jetbrains.com"))
    assertFalse(isEmployeeEmail("dev@jetbrains.com.evil.com", "jetbrains.com"))
    assertFalse(isEmployeeEmail(null, "jetbrains.com"))
  }

  @Test fun `access-token INTERNAL user_state is an employee, identity from global_user_id`() {
    val id = resolveEmployeeIdentity(claims("user_state" to "INTERNAL", "global_user_id" to "g-1", "sub" to "22676136"), "jetbrains.com")
    assertEquals("g-1", id)
  }

  @Test fun `id-token jetbrains email is an employee, prefers global_user_id over user_id`() {
    val id = resolveEmployeeIdentity(claims("email" to "dev@jetbrains.com", "user_id" to "u-1", "global_user_id" to "g-1"), "jetbrains.com")
    assertEquals("g-1", id)
  }

  @Test fun `id-token identity falls back to user_id when no global_user_id`() {
    val id = resolveEmployeeIdentity(claims("email" to "dev@jetbrains.com", "user_id" to "u-1"), "jetbrains.com")
    assertEquals("u-1", id)
  }

  @Test fun `external user is denied - not INTERNAL and not jetbrains email`() {
    assertNull(resolveEmployeeIdentity(claims("user_state" to "REGULAR", "email" to "x@gmail.com", "global_user_id" to "g-2"), "jetbrains.com"))
    assertNull(resolveEmployeeIdentity(claims("global_user_id" to "g-3"), "jetbrains.com"))
  }

  // --- JB token verification (RS256 id token + ES256 access token) against a JWKS ---

  private fun futureExp() = Date.from(Instant.now().plusSeconds(600))

  @Test fun `ES256 access token verifies against the EC JWKS and resolves an INTERNAL employee`() {
    val ec = ECKeyGenerator(Curve.P_256).keyID("2").generate()
    val jwt = SignedJWT(
      JWSHeader.Builder(JWSAlgorithm.ES256).keyID("2").build(),
      JWTClaimsSet.Builder()
        .issuer("https://oauth.account.jetbrains.com/")
        .audience(listOf("jb-authn-service", "jba", "ide"))
        .claim("user_state", "INTERNAL")
        .claim("global_user_id", "3a1f721c")
        .claim("sub", "22676136")
        .expirationTime(futureExp())
        .build()
    ).apply { sign(ECDSASigner(ec)) }.serialize()

    val validator = JwtValidator(JWKSet(ec.toPublicJWK()))
    val claims = validator.validateAndExtract(jwt)
    assertNotNull(claims)
    assertEquals("3a1f721c", resolveEmployeeIdentity(claims, "jetbrains.com"))
  }

  @Test fun `RS256 id token verifies against the RSA JWKS and resolves by email`() {
    val rsa = RSAKeyGenerator(2048).keyID("public:abc").generate()
    val jwt = SignedJWT(
      JWSHeader.Builder(JWSAlgorithm.RS256).keyID("public:abc").build(),
      JWTClaimsSet.Builder()
        .issuer("https://oauth.account.jetbrains.com/")
        .audience("ide")
        .claim("email", "dev@jetbrains.com")
        .claim("user_id", "a7xt")
        .claim("global_user_id", "3a1f721c")
        .expirationTime(futureExp())
        .build()
    ).apply { sign(RSASSASigner(rsa)) }.serialize()

    val validator = JwtValidator(JWKSet(rsa.toPublicJWK()))
    val claims = validator.validateAndExtract(jwt)
    assertNotNull(claims)
    assertEquals("3a1f721c", resolveEmployeeIdentity(claims, "jetbrains.com"))
  }

  @Test fun `token signed by a key absent from the JWKS is rejected`() {
    val real = ECKeyGenerator(Curve.P_256).keyID("2").generate()
    val attacker = ECKeyGenerator(Curve.P_256).keyID("2").generate()
    val jwt = SignedJWT(
      JWSHeader.Builder(JWSAlgorithm.ES256).keyID("2").build(),
      JWTClaimsSet.Builder().issuer("x").audience("ide").claim("user_state", "INTERNAL").expirationTime(futureExp()).build()
    ).apply { sign(ECDSASigner(attacker)) }.serialize()

    // Validator only trusts `real`; the attacker key shares the kid but not the key material.
    assertNull(JwtValidator(JWKSet(real.toPublicJWK())).validateAndExtract(jwt))
  }

  @Test fun `token without ide or toolbox audience is rejected`() {
    val ec = ECKeyGenerator(Curve.P_256).keyID("2").generate()
    val jwt = SignedJWT(
      JWSHeader.Builder(JWSAlgorithm.ES256).keyID("2").build(),
      JWTClaimsSet.Builder().issuer("x").audience("some-other-service").claim("user_state", "INTERNAL").expirationTime(futureExp()).build()
    ).apply { sign(ECDSASigner(ec)) }.serialize()

    assertNull(JwtValidator(JWKSet(ec.toPublicJWK())).validateAndExtract(jwt))
  }
}
