package org.jetbrains.ifed.assigner.service

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.Ed25519Signer
import com.nimbusds.jose.crypto.Ed25519Verifier
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jose.jwk.JWKMatcher
import com.nimbusds.jose.jwk.JWKSelector
import com.nimbusds.jose.jwk.OctetKeyPair
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.source.RemoteJWKSet
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import org.slf4j.LoggerFactory
import java.net.URL
import java.security.MessageDigest
import java.time.Instant
import java.util.Date

private val log = LoggerFactory.getLogger("assigner.auth")

data class AuthConfig(
  val goodKey: OctetKeyPair,
  val badKey: OctetKeyPair,
  val pubKey: OctetKeyPair,
  val secret: String,
  val expirationMin: Long,
  val proofKeySpec: String,
)

internal fun sha256Hex(input: String): String =
  MessageDigest.getInstance("SHA-256")
    .digest(input.toByteArray())
    .joinToString("") { "%02x".format(it) }

internal class TokenGenerator(private val config: AuthConfig) {
  fun generate(proofValid: Boolean): String {
    val effectiveKey = if (proofValid) config.goodKey else config.badKey
    val expiry = Date.from(Instant.now().plusSeconds(config.expirationMin * 60L))
    val claims = JWTClaimsSet.Builder()
      .expirationTime(expiry)
      .claim("ssh", sha256Hex(config.secret))
      .build()
    val header = JWSHeader.Builder(JWSAlgorithm.EdDSA).keyID(effectiveKey.keyID).build()
    return SignedJWT(header, claims).apply { sign(Ed25519Signer(effectiveKey)) }.serialize()
  }
}

internal class TokenValidator(private val config: AuthConfig) {
  fun validate(authHeader: String?): Boolean {
    if (authHeader == null || !authHeader.startsWith("Bearer ")) return false
    val raw = authHeader.removePrefix("Bearer ").trim()
    return try {
      val jwt = SignedJWT.parse(raw)
      if (!jwt.verify(Ed25519Verifier(config.pubKey.toPublicJWK()))) return false
      val claims = jwt.jwtClaimsSet
      if (Date().after(claims.expirationTime)) return false
      claims.getStringClaim("ssh") == sha256Hex(config.secret)
    } catch (e: Exception) {
      log.warn("Token validation failed: ${e.message}")
      false
    }
  }
}

internal class ProofValidator(private val proofKeySpec: String) {
  fun validate(proofToken: String): Boolean {
    return try {
      val jwt = SignedJWT.parse(proofToken)
      val key: RSAKey = when {
        proofKeySpec.startsWith("https://") -> {
          val source = RemoteJWKSet<SecurityContext>(URL(proofKeySpec))
          val selector = JWKSelector(JWKMatcher.Builder().keyID(jwt.header.keyID).build())
          source.get(selector, null).firstOrNull() as? RSAKey ?: return false
        }
        else -> RSAKey.parseFromPEMEncodedObjects(proofKeySpec) as RSAKey
      }
      if (!jwt.verify(RSASSAVerifier(key.toRSAPublicKey()))) return false
      val claims = jwt.jwtClaimsSet
      val audience = claims.audience
      if ("ide" !in audience && "toolbox" !in audience) return false
      claims.getStringClaim("user_id") != null
    } catch (e: Exception) {
      log.warn("Proof validation failed: ${e.message}")
      false
    }
  }
}

fun buildAuthConfigFromEnv(): AuthConfig? {
  val goodKeyJson = System.getenv("AUTH_GOOD_KEY_JWK") ?: return null
  val badKeyJson = System.getenv("AUTH_BAD_KEY_JWK") ?: return null
  val secret = System.getenv("AUTH_SECRET") ?: return null
  val proofKeySpec = System.getenv("AUTH_PROOF_KEY_SPEC") ?: return null
  val expirationMin = System.getenv("AUTH_EXPIRATION_MIN")?.toLongOrNull() ?: 60L
  val goodKey = OctetKeyPair.parse(goodKeyJson)
  return AuthConfig(
    goodKey = goodKey,
    badKey = OctetKeyPair.parse(badKeyJson),
    pubKey = goodKey.toPublicJWK(),
    secret = secret,
    expirationMin = expirationMin,
    proofKeySpec = proofKeySpec,
  )
}
