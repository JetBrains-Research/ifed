package org.jetbrains.ifed.artifactStorage.api

/**
 * Path rules shared by every storage backend and by the server-side code that builds
 * artifact paths out of client-supplied identifiers, so a path one backend refuses
 * cannot slip through another.
 *
 * Rejected values are untrusted, so they never appear in the failure message.
 */
object ArtifactPaths {
  /** A single path component: no separators, no dot-segments, no control characters. */
  private val SAFE_SEGMENT = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")

  fun isSafeSegment(segment: String) = SAFE_SEGMENT.matches(segment)

  fun requireSafeSegment(segment: String, what: String) =
    require(isSafeSegment(segment)) { "Invalid $what: not a safe path segment" }

  /**
   * Relative, dot-segment free, no empty segments — what every backend must accept.
   * The empty string is the "no artifact" reference and stays inside any prefix.
   */
  fun isSafePath(path: String): Boolean {
    if (path.isEmpty()) return true
    if (path.contains('\\')) return false
    if (path.any { it.code < 0x20 || it.code == 0x7F }) return false
    return path.split('/').all { it.isNotEmpty() && it != "." && it != ".." }
  }

  fun requireSafePath(path: String) = require(isSafePath(path)) { "Invalid artifact path" }
}
