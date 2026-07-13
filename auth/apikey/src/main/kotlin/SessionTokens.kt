package org.jetbrains.ifed.auth.apikey

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import org.slf4j.LoggerFactory
import java.security.KeyFactory
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAPublicKeySpec
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.Date

private val log = LoggerFactory.getLogger("auth-session")

/** Issuer stamped on every ifed-minted session/refresh token; lets the validator route ifed vs JB tokens. */
const val IFED_SESSION_ISSUER = "ifed-session"

/** Custom claim distinguishing the short-lived access token from the long-lived refresh token. */
private const val TOKEN_USE_CLAIM = "token_use"
private const val TOKEN_USE_ACCESS = "access"
private const val TOKEN_USE_REFRESH = "refresh"

/** The `email` claim is carried on the refresh token so employee status can be re-checked on every refresh. */
private const val EMAIL_CLAIM = "email"
private const val USER_ID_CLAIM = "user_id"

/**
 * Configuration for the session-token exchange. The signing key mints ifed session tokens (and its
 * public part verifies them); the TTLs bound access-token and refresh-token lifetime; the allowed
 * email domain is the server-side "JetBrains employees only" gate applied at issue and refresh time.
 */
class SessionConfig(
  val signingKey: RSAKey,
  val accessTtl: Duration,
  val refreshTtl: Duration,
  val allowedEmailDomain: String,
) {
  companion object {
    fun fromEnv(): SessionConfig? {
      val keySpec = System.getenv("IFED_SESSION_SIGNING_KEY")?.takeIf { it.isNotBlank() } ?: return null
      val parsed = parseSigningKey(keySpec)
      val kid = System.getenv("IFED_SESSION_KEY_ID")?.takeIf { it.isNotBlank() }
      val signingKey = if (kid != null) RSAKey.Builder(parsed).keyID(kid).build() else parsed
      val accessMinutes = System.getenv("IFED_SESSION_ACCESS_TTL_MINUTES")?.toLongOrNull() ?: 60L
      val refreshHours = System.getenv("IFED_SESSION_REFRESH_TTL_HOURS")?.toLongOrNull() ?: 24L
      val domain = System.getenv("IFED_SESSION_ALLOWED_EMAIL_DOMAIN")?.takeIf { it.isNotBlank() } ?: "jetbrains.com"
      return SessionConfig(
        signingKey = signingKey,
        accessTtl = Duration.ofMinutes(accessMinutes),
        refreshTtl = Duration.ofHours(refreshHours),
        allowedEmailDomain = domain,
      )
    }

    /**
     * Parses the signing key from a single-line JWK JSON (env-file friendly) or a PKCS#8 PEM block
     * (`openssl genrsa | openssl pkcs8 -topk8 -nocrypt`). PEM is decoded with the JDK's own KeyFactory
     * rather than Nimbus's `parseFromPEMEncodedObjects`, which requires BouncyCastle on the classpath.
     */
    fun parseSigningKey(spec: String): RSAKey {
      if (spec.trimStart().startsWith("{")) {
        val jwk = RSAKey.parse(spec)
        require(jwk.isPrivate) { "IFED_SESSION_SIGNING_KEY JWK must contain the RSA private key" }
        return jwk
      }
      val der = Base64.getMimeDecoder().decode(
        spec.replace(Regex("-----(BEGIN|END)[^-]*-----"), "").replace(Regex("\\s"), "")
      )
      val factory = KeyFactory.getInstance("RSA")
      val privateKey = factory.generatePrivate(PKCS8EncodedKeySpec(der)) as? RSAPrivateCrtKey
        ?: error("IFED_SESSION_SIGNING_KEY must be a PKCS#8 RSA private key (BEGIN PRIVATE KEY)")
      val publicKey = factory.generatePublic(
        RSAPublicKeySpec(privateKey.modulus, privateKey.publicExponent)
      ) as RSAPublicKey
      return RSAKey.Builder(publicKey).privateKey(privateKey).build()
    }
  }
}

/** JSON body returned by `/session/v1/create` and `/session/v1/refresh`. */
data class SessionResponse(
  val accessToken: String,
  val refreshToken: String,
  val expiresInSeconds: Long,
)

/**
 * Verifies an email is that of a JetBrains employee for the purpose of data collection. The gate is a
 * case-insensitive `@<domain>` suffix match (default `jetbrains.com`). This is the single point where
 * "only JetBrains employees are affected" is enforced server-side; a bypassed/modified IDE client that
 * skips the local check still cannot obtain a session token without a JetBrains-domain id token.
 */
fun isEmployeeEmail(email: String?, allowedDomain: String): Boolean =
  email != null && email.trim().lowercase().endsWith("@${allowedDomain.lowercase()}")

/**
 * Mints and validates ifed session tokens. Both tokens are RS256-signed by [SessionConfig.signingKey];
 * the access token is presented on every assigner request, the refresh token only to the
 * session-refresh endpoint. Stateless by design (no server-side session store) — revocation, if ever
 * required, is a follow-up; today the refresh TTL bounds how long a departed employee stays authorized.
 */
class SessionTokenService(private val config: SessionConfig) {
  private val signer = RSASSASigner(config.signingKey)
  private val verifier = RSASSAVerifier(config.signingKey.toPublicJWK().toRSAPublicKey())
  private val keyId: String? = config.signingKey.keyID

  /** Result of validating an id token / refresh token: the identity claims needed to mint the next token. */
  data class Identity(val userId: String, val email: String?)

  /** The server-side "JetBrains employees only" gate, applied to the JB id token's `email` at session creation. */
  fun isAllowedEmail(email: String?): Boolean = isEmployeeEmail(email, config.allowedEmailDomain)

  fun mint(userId: String, email: String): SessionResponse {
    val now = Instant.now()
    val accessToken = sign(
      JWTClaimsSet.Builder()
        .issuer(IFED_SESSION_ISSUER)
        .audience("ide")
        .claim(USER_ID_CLAIM, userId)
        .claim(TOKEN_USE_CLAIM, TOKEN_USE_ACCESS)
        .issueTime(Date.from(now))
        .expirationTime(Date.from(now.plus(config.accessTtl)))
        .build()
    )
    val refreshToken = sign(
      JWTClaimsSet.Builder()
        .issuer(IFED_SESSION_ISSUER)
        .claim(USER_ID_CLAIM, userId)
        .claim(EMAIL_CLAIM, email)
        .claim(TOKEN_USE_CLAIM, TOKEN_USE_REFRESH)
        .issueTime(Date.from(now))
        .expirationTime(Date.from(now.plus(config.refreshTtl)))
        .build()
    )
    return SessionResponse(accessToken, refreshToken, config.accessTtl.seconds)
  }

  /** Validates the ifed session **access** token presented on assigner requests: signature, issuer, expiry, `aud=ide`, `user_id`. */
  fun validateAccessToken(token: String): Boolean {
    val claims = verifyIfedToken(token, TOKEN_USE_ACCESS) ?: return false
    if ("ide" !in claims.audience) return false
    return claims.getStringClaim(USER_ID_CLAIM) != null
  }

  /**
   * Validates the ifed **refresh** token and returns the identity to mint from, but only if the embedded
   * email still passes the employee gate — so a user who is no longer a JetBrains employee cannot refresh.
   */
  fun validateRefreshToken(token: String): Identity? {
    val claims = verifyIfedToken(token, TOKEN_USE_REFRESH) ?: return null
    val userId = claims.getStringClaim(USER_ID_CLAIM) ?: return null
    val email = claims.getStringClaim(EMAIL_CLAIM)
    if (!isEmployeeEmail(email, config.allowedEmailDomain)) {
      log.warn("Refresh rejected: token subject is no longer within the allowed email domain")
      return null
    }
    return Identity(userId, email)
  }

  private fun verifyIfedToken(token: String, expectedUse: String): JWTClaimsSet? {
    return try {
      val jwt = SignedJWT.parse(token)
      if (!jwt.verify(verifier)) return null
      val claims = jwt.jwtClaimsSet
      if (claims.issuer != IFED_SESSION_ISSUER) return null
      if (claims.getStringClaim(TOKEN_USE_CLAIM) != expectedUse) return null
      val expiration = claims.expirationTime
      if (expiration == null || expiration.before(Date())) return null
      claims
    } catch (e: Exception) {
      log.debug("ifed session token validation failed: ${e.message}")
      null
    }
  }

  private fun sign(claims: JWTClaimsSet): String {
    val header = JWSHeader.Builder(JWSAlgorithm.RS256).apply { if (keyId != null) keyID(keyId) }.build()
    return SignedJWT(header, claims).apply { sign(signer) }.serialize()
  }
}
