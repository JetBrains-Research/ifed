package org.jetbrains.ifed.assigner.service

import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jose.jwk.JWKMatcher
import com.nimbusds.jose.jwk.JWKSelector
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.source.RemoteJWKSet
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jwt.SignedJWT
import org.slf4j.LoggerFactory
import java.net.URL

private val log = LoggerFactory.getLogger("assigner.auth")

data class AuthConfig(
  val proofKeySpec: String,
  val apiKeys: Set<String>,
)

internal class JwtValidator(proofKeySpec: String) {
  // RemoteJWKSet is long-lived and handles caching + periodic refresh internally.
  private val remoteKeySet: RemoteJWKSet<SecurityContext>?
  private val staticKey: RSAKey?

  init {
    if (proofKeySpec.startsWith("https://")) {
      remoteKeySet = RemoteJWKSet(URL(proofKeySpec))
      staticKey = null
    } else {
      remoteKeySet = null
      staticKey = RSAKey.parseFromPEMEncodedObjects(proofKeySpec) as RSAKey
    }
  }

  fun validate(token: String): Boolean {
    return try {
      val jwt = SignedJWT.parse(token)
      val key: RSAKey = if (remoteKeySet != null) {
        val selector = JWKSelector(JWKMatcher.Builder().keyID(jwt.header.keyID).build())
        remoteKeySet.get(selector, null)?.filterIsInstance<RSAKey>()?.firstOrNull() ?: return false
      } else {
        staticKey!!
      }
      if (!jwt.verify(RSASSAVerifier(key.toRSAPublicKey()))) return false
      val claims = jwt.jwtClaimsSet
      val audience = claims.audience
      if ("ide" !in audience && "toolbox" !in audience) return false
      claims.getStringClaim("user_id") != null
    } catch (e: Exception) {
      log.debug("JWT validation failed: ${e.message}")
      false
    }
  }
}

internal class RequestValidator(config: AuthConfig) {
  private val apiKeys = config.apiKeys
  private val jwtValidator: JwtValidator? =
    if (config.proofKeySpec.isNotEmpty()) JwtValidator(config.proofKeySpec) else null

  fun validate(authHeader: String?): Boolean {
    if (authHeader == null || !authHeader.startsWith("Bearer ")) return false
    val token = authHeader.removePrefix("Bearer ").trim()
    if (token.isEmpty()) return false
    // API key check first — no crypto, fast path for hive agents.
    if (token in apiKeys) return true
    return jwtValidator?.validate(token) ?: false
  }
}

fun buildAuthConfigFromEnv(): AuthConfig? {
  val proofKeySpec = System.getenv("AUTH_PROOF_KEY_SPEC")
  val apiKeysRaw = System.getenv("AUTH_API_KEYS")
  if (proofKeySpec == null && apiKeysRaw == null) return null
  val apiKeys = apiKeysRaw
    ?.split(",")
    ?.map { it.trim() }
    ?.filter { it.isNotEmpty() }
    ?.toSet()
    ?: emptySet()
  return AuthConfig(
    proofKeySpec = proofKeySpec ?: "",
    apiKeys = apiKeys,
  )
}
