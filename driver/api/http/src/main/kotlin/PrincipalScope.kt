package org.jetbrains.ifed.driver.api.http

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

private const val TAG_HEX_LEN = 16
private const val GROUP_KEY_HEX_LEN = 32

// NUL domain separator, constructed rather than inlined: a raw NUL byte would make this file binary to grep.
private val SEPARATOR = Char(0).toString()

// Maps to HTTP 400 at the route and to a clean CLI error locally.
class InvalidUploadTargetException(message: String) : IllegalArgumentException(message)

// A target is a relative name inside the caller's own prefix; anything else could escape the namespace.
fun validateUploadTarget(target: String) {
  if (target.contains("..") || target.startsWith("/")) throw InvalidUploadTargetException("Invalid upload target: $target")
}

fun uploadPrefix(principal: String): String = "uploads/${principalTag(principal)}/"

// Agent-visible separation group, derived server-side so one tenant cannot address another tenant's group.
fun separationGroupKeyOf(principal: String, clientKey: String): String =
  sha256Hex(principal + SEPARATOR + clientKey).take(GROUP_KEY_HEX_LEN)

// Accepted trade-off: a namespace, not a secret — the tag is a plain digest of a guessable email and is agent-visible.
private fun principalTag(principal: String): String =
  if (principal == DEFAULT_PRINCIPAL) DEFAULT_PRINCIPAL else sha256Hex(principal).take(TAG_HEX_LEN)

private fun sha256Hex(value: String): String =
  MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(StandardCharsets.UTF_8))
    .joinToString("") { "%02x".format(it) }
