package org.jetbrains.ifed.auth.apikey

import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.JWKMatcher
import com.nimbusds.jose.jwk.JWKSelector
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.source.ImmutableJWKSet
import com.nimbusds.jose.jwk.source.JWKSource
import com.nimbusds.jose.jwk.source.JWKSourceBuilder
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import org.slf4j.LoggerFactory
import java.net.URL
import java.util.Date

private val log = LoggerFactory.getLogger(JwtValidator::class.java)

internal class JwtValidator {
  private val jwkSource: JWKSource<SecurityContext>?
  private val staticKey: RSAKey?

  constructor(proofKeySpec: String) {
    if (proofKeySpec.startsWith("https://")) {
      jwkSource = JWKSourceBuilder.create<SecurityContext>(URL(proofKeySpec)).build()
      staticKey = null
    } else {
      jwkSource = null
      staticKey = RSAKey.parseFromPEMEncodedObjects(proofKeySpec) as RSAKey
    }
  }

  /** Test/DI entry point: verify against an in-memory JWK set (supports RSA and EC keys). */
  internal constructor(jwkSet: JWKSet) {
    jwkSource = ImmutableJWKSet(jwkSet)
    staticKey = null
  }

  fun validate(token: String): Boolean = validateAndExtract(token) != null

  /**
   * Verifies a JetBrains-issued token against the well-known JWKS (unexpired, `aud` ∈ {ide, toolbox})
   * and returns its claims, or null if invalid. Accepts both credential shapes the IDE may present:
   * the JBA id token (RS256) and the OAuth access token (ES256). The caller derives the employee gate
   * and identity from the returned claims (see [resolveEmployeeIdentity]).
   */
  fun validateAndExtract(token: String): JWTClaimsSet? {
    return try {
      val jwt = SignedJWT.parse(token)
      val verified = if (jwkSource != null) {
        val selector = JWKSelector(JWKMatcher.Builder().keyID(jwt.header.keyID).build())
        when (val jwk = jwkSource.get(selector, null)?.firstOrNull()) {
          is RSAKey -> jwt.verify(RSASSAVerifier(jwk.toRSAPublicKey()))
          is ECKey -> jwt.verify(ECDSAVerifier(jwk.toECPublicKey()))
          else -> return null
        }
      } else {
        jwt.verify(RSASSAVerifier(staticKey!!.toRSAPublicKey()))
      }
      if (!verified) return null
      val claims = jwt.jwtClaimsSet
      val expiration = claims.expirationTime
      if (expiration == null || expiration.before(Date())) return null
      val audience = claims.audience
      if ("ide" !in audience && "toolbox" !in audience) return null
      claims
    } catch (e: Exception) {
      log.debug("JWT validation failed: ${e.message}")
      null
    }
  }
}
