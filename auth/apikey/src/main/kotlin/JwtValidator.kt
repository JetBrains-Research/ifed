package org.jetbrains.ifed.auth.apikey

import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jose.jwk.JWKMatcher
import com.nimbusds.jose.jwk.JWKSelector
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.source.JWKSource
import com.nimbusds.jose.jwk.source.JWKSourceBuilder
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import org.slf4j.LoggerFactory
import java.net.URL
import java.util.Date

private val log = LoggerFactory.getLogger(JwtValidator::class.java)

internal class JwtValidator(proofKeySpec: String) {
  private val jwkSource: JWKSource<SecurityContext>?
  private val staticKey: RSAKey?

  init {
    if (proofKeySpec.startsWith("https://")) {
      jwkSource = JWKSourceBuilder.create<SecurityContext>(URL(proofKeySpec)).build()
      staticKey = null
    } else {
      jwkSource = null
      staticKey = RSAKey.parseFromPEMEncodedObjects(proofKeySpec) as RSAKey
    }
  }

  fun validate(token: String): Boolean = validateAndExtract(token) != null

  /**
   * Verifies a JetBrains-issued id token (RS256 against the well-known JWKS, unexpired, `aud` ∈
   * {ide, toolbox}, `user_id` present) and returns its claims, or null if it is invalid. Used by the
   * `/session/v1/create` endpoint, which additionally requires a JetBrains-domain `email` claim before
   * minting a session token.
   */
  fun validateAndExtract(token: String): JWTClaimsSet? {
    return try {
      val jwt = SignedJWT.parse(token)
      val key: RSAKey = if (jwkSource != null) {
        val selector = JWKSelector(JWKMatcher.Builder().keyID(jwt.header.keyID).build())
        jwkSource.get(selector, null)?.filterIsInstance<RSAKey>()?.firstOrNull() ?: return null
      } else {
        staticKey!!
      }
      if (!jwt.verify(RSASSAVerifier(key.toRSAPublicKey()))) return null
      val claims = jwt.jwtClaimsSet
      val expiration = claims.expirationTime
      if (expiration == null || expiration.before(Date())) return null
      val audience = claims.audience
      if ("ide" !in audience && "toolbox" !in audience) return null
      if (claims.getStringClaim("user_id") == null) return null
      claims
    } catch (e: Exception) {
      log.debug("JWT validation failed: ${e.message}")
      null
    }
  }
}
