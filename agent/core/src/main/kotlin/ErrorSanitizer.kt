package org.jetbrains.ifed.agent.core

import org.jetbrains.ifed.assigner.api.http.AgentErrorReport

/**
 * Turns a [Throwable] into a short, redacted, stack-trace-free message suitable for
 * transmission to the server for aggregation.
 *
 * Rules:
 *   1. Start with `e.message ?: e::class.java.simpleName`.
 *   2. Strip ANSI/C0/C1 control characters, then redact UUIDs, filesystem paths,
 *      IPv4/IPv6 addresses, and hex hashes (>=16 chars).
 *   3. Prepend the exception class simple name (`"ClassName: <redacted message>"`).
 *   4. Trim to at most [MAX_LENGTH] chars (truncating with a `...` suffix).
 *
 * The original [Throwable.stackTrace], [Throwable.toString], or [Throwable.cause] stack
 * are never serialized, transmitted, or logged through this utility.
 *
 * Best-effort redaction. Known unmatched patterns (accepted limitations):
 * - Short hex tokens (<16 chars): too many false positives to redact
 * - JWT / base64 blobs: would over-redact normal text containing long words
 * - Email addresses, URL params, UNC paths: not currently targeted
 *
 * The sanitizer is the first line of defense; operators should treat all error
 * messages as potentially sensitive until further hardening.
 */
object ErrorSanitizer {
  const val MAX_LENGTH: Int = AgentErrorReport.MAX_MESSAGE_LENGTH

  // ANSI CSI: ESC [ params? final-byte.  e.g. ESC[0m, ESC[38;5;200m
  private val ANSI_CSI_REGEX = Regex("""\x1B\[[0-9;?]*[A-Za-z]""")
  // ANSI OSC: ESC ] ... ST, where ST is either BEL (0x07) or ESC \\.
  private val ANSI_OSC_REGEX = Regex("""\x1B\][^\x07\x1B]*(?:\x07|\x1B\\)""")
  // Any remaining C0 control (incl. \n, \r, \t), DEL, and C1 range (U+0080..U+009F).
  // Newlines are intentionally included so multi-line exception messages collapse to spaces,
  // preventing injection of fake lines into plain-text summaries downstream.
  private val CONTROL_CHAR_REGEX = Regex("[\\x00-\\x1F\\x7F-\\u009F]")
  // Run of whitespace (including the spaces introduced by control-char replacement).
  private val WHITESPACE_RUN_REGEX = Regex("""\s+""")

  private val UUID_REGEX = Regex("""\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\b""")
  // Inclusive path regex: absolute (/, C:\), relative (./ ../), home (~), or file:// URI.
  // Paths may contain spaces (common on macOS/Windows). We match greedily up to structural
  // delimiters; this can over-redact a sentence following a path. That's safer than leaking
  // the path's remaining components after the first space.
  private val PATH_REGEX = Regex("""(?:file://|~|\.{1,2}/|/|[A-Za-z]:\\)[^\n\r"'`<>|]+""")
  private val IPV4_REGEX = Regex("""\b\d{1,3}(?:\.\d{1,3}){3}\b""")
  // Pragmatic IPv6 matcher with two branches:
  //   1. Leading "::" forms (::, ::1, ::ffff:1.2.3.4). Anchored on a non-hex-colon
  //      boundary to avoid eating embedded "::" in non-IPv6 substrings.
  //   2. Non-leading forms: either "::"-compressed (fe80::1, 2001:db8::1) or full
  //      2+ group addresses. Requires at least two distinct colon separators so a
  //      lone "word:" (e.g. "found:") is not mistaken for an IPv6 address.
  // Covers canonical, loopback, link-local, and IPv4-mapped shapes.
  private val IPV6_REGEX = Regex(
    // Branch 1: leading ::
    """(?<![0-9a-fA-F:])::(?:[0-9a-fA-F]{1,4}(?::[0-9a-fA-F]{1,4}){0,6})?(?![0-9a-fA-F:])""" +
      "|" +
      // Branch 2a: "::"-compressed non-leading (at least one group before "::").
      """\b(?:[0-9a-fA-F]{1,4}:){1,6}:(?:[0-9a-fA-F]{1,4}(?::[0-9a-fA-F]{1,4}){0,6})?(?![0-9a-fA-F:])""" +
      "|" +
      // Branch 2b: uncompressed full form — at least two ":"-separated hex groups,
      // each group 1–4 hex chars, 3–8 groups total.
      """\b[0-9a-fA-F]{1,4}(?::[0-9a-fA-F]{1,4}){2,7}\b"""
  )
  private val HEX_HASH_REGEX = Regex("""\b[0-9a-fA-F]{16,}\b""")

  fun sanitize(e: Throwable): String {
    val rawMessage = e.message ?: e::class.java.simpleName
    val redacted = redact(rawMessage)
    val className = e::class.java.simpleName
    val combined = "$className: $redacted"
    return if (combined.length <= MAX_LENGTH) {
      combined
    } else {
      // keep exception class prefix visible, truncate payload
      val suffix = "..."
      val budget = (MAX_LENGTH - suffix.length).coerceAtLeast(0)
      combined.take(budget) + suffix
    }
  }

  /**
   * Redaction pipeline, applied in a deterministic order:
   *   1. ANSI escape sequences are stripped outright (no replacement char).
   *   2. Remaining C0/C1/DEL control characters (including newlines) collapse to a
   *      single space so multi-line injection is impossible and adjacent tokens don't fuse.
   *   3. UUIDs before the hex-hash rule (UUIDs contain hex and would otherwise be
   *      partially matched or mis-redacted).
   *   4. Paths before IPs (path regex may contain slashes adjacent to IP-ish bytes).
   *   5. IPv4, then IPv6.
   *   6. Hex hashes last (catches anything not already caught by UUID/path rules).
   *   7. Finally, collapse runs of whitespace and trim — the replacement spaces from
   *      step 2 can leave messy output.
   */
  private fun redact(input: String): String {
    var s = input
    // 1. ANSI escape sequences → drop entirely
    s = ANSI_CSI_REGEX.replace(s, "")
    s = ANSI_OSC_REGEX.replace(s, "")
    // 2. Lingering control chars (incl. bare ESC, DEL, C1, \n, \r, \t) → single space
    s = CONTROL_CHAR_REGEX.replace(s, " ")
    // 3–6. Content redactions
    s = UUID_REGEX.replace(s, "<uuid>")
    s = PATH_REGEX.replace(s, "<path>")
    s = IPV4_REGEX.replace(s, "<ip>")
    s = IPV6_REGEX.replace(s, "<ip>")
    s = HEX_HASH_REGEX.replace(s, "<hash>")
    // 7. Normalize whitespace produced by the replacements above.
    s = WHITESPACE_RUN_REGEX.replace(s, " ").trim()
    return s
  }
}
