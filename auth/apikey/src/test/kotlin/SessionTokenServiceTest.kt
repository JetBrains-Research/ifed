package org.jetbrains.ifed.auth.apikey

import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import java.security.KeyPairGenerator
import java.time.Duration
import java.util.Base64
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

  @Test fun `minted access token validates`() {
    val svc = service()
    val session = svc.mint("user-1", "dev@jetbrains.com")
    assertTrue(svc.validateAccessToken(session.accessToken))
    assertEquals(Duration.ofMinutes(60).seconds, session.expiresInSeconds)
  }

  @Test fun `refresh token is not accepted as an access token and vice versa`() {
    val svc = service()
    val session = svc.mint("user-1", "dev@jetbrains.com")
    // token_use separation: the long-lived refresh token must not authorize assigner requests.
    assertFalse(svc.validateAccessToken(session.refreshToken))
    // and the access token must not be usable to refresh.
    assertNull(svc.validateRefreshToken(session.accessToken))
  }

  @Test fun `refresh token yields the same identity`() {
    val svc = service()
    val session = svc.mint("user-1", "dev@jetbrains.com")
    val identity = svc.validateRefreshToken(session.refreshToken)
    assertNotNull(identity)
    assertEquals("user-1", identity.userId)
    assertEquals("dev@jetbrains.com", identity.email)
  }

  @Test fun `refresh is denied when the embedded email is no longer an employee`() {
    val svc = service()
    // A refresh token minted for a non-employee email must not be refreshable (employee re-check).
    val session = svc.mint("user-2", "someone@gmail.com")
    assertNull(svc.validateRefreshToken(session.refreshToken))
  }

  @Test fun `tokens signed by a different key are rejected`() {
    val issuer = service()
    val attacker = service()
    val session = attacker.mint("user-1", "dev@jetbrains.com")
    assertFalse(issuer.validateAccessToken(session.accessToken))
    assertNull(issuer.validateRefreshToken(session.refreshToken))
  }

  @Test fun `expired access token is rejected`() {
    val svc = service(accessTtl = Duration.ofSeconds(-1))
    val session = svc.mint("user-1", "dev@jetbrains.com")
    assertFalse(svc.validateAccessToken(session.accessToken))
  }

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
    val session = svc.mint("user-1", "dev@jetbrains.com")
    assertTrue(svc.validateAccessToken(session.accessToken))
  }

  @Test fun `jwk json signing key parses`() {
    val jwk = RSAKeyGenerator(2048).keyID("k1").generate().toJSONString()
    val key = SessionConfig.parseSigningKey(jwk)
    assertTrue(key.isPrivate)
  }

  @Test fun `employee email gate is case-insensitive and domain-anchored`() {
    val svc = service()
    assertTrue(svc.isAllowedEmail("Dev@JetBrains.com"))
    assertTrue(svc.isAllowedEmail("dev@jetbrains.com"))
    assertFalse(svc.isAllowedEmail("dev@gmail.com"))
    assertFalse(svc.isAllowedEmail("dev@notjetbrains.com"))
    assertFalse(svc.isAllowedEmail("dev@jetbrains.com.evil.com"))
    assertFalse(svc.isAllowedEmail(null))
  }
}
