package org.jetbrains.ifed.auth.apikey

import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jose.jwk.JWKMatcher
import com.nimbusds.jose.jwk.JWKSelector
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.source.JWKSource
import com.nimbusds.jose.jwk.source.JWKSourceBuilder
import com.nimbusds.jose.proc.SecurityContext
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

  fun validate(token: String): Boolean {
    return try {
      val jwt = SignedJWT.parse(token)
      val key: RSAKey = if (jwkSource != null) {
        val selector = JWKSelector(JWKMatcher.Builder().keyID(jwt.header.keyID).build())
        jwkSource.get(selector, null)?.filterIsInstance<RSAKey>()?.firstOrNull() ?: return false
      } else {
        staticKey!!
      }
      if (!jwt.verify(RSASSAVerifier(key.toRSAPublicKey()))) return false
      val claims = jwt.jwtClaimsSet
      val expiration = claims.expirationTime
      if (expiration == null || expiration.before(Date())) return false
      val audience = claims.audience
      if ("ide" !in audience && "toolbox" !in audience) return false
      claims.getStringClaim("user_id") != null
    } catch (e: Exception) {
      log.debug("JWT validation failed: ${e.message}")
      false
    }
  }
}
