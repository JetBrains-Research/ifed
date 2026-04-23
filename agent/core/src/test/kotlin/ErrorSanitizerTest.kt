package org.jetbrains.ifed.agent.core

import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ErrorSanitizerTest {

  // --- Basic ---

  @Test
  fun `basic exception includes class name and message`() {
    val result = ErrorSanitizer.sanitize(IllegalStateException("boom"))
    assertContains(result, "IllegalStateException")
    assertContains(result, "boom")
  }

  @Test
  fun `result never exceeds max length`() {
    val result = ErrorSanitizer.sanitize(IllegalStateException("boom"))
    assertTrue(result.length <= ErrorSanitizer.MAX_LENGTH)
  }

  // --- Null message ---

  @Test
  fun `null message falls back to class name without crashing`() {
    val ex = object : Throwable() {}
    // Throwable with explicit null message
    val exWithNull = RuntimeException(null as String?)
    val result = ErrorSanitizer.sanitize(exWithNull)
    // Should not throw, should contain class name
    assertContains(result, "RuntimeException")
  }

  @Test
  fun `null message output within max length`() {
    val ex = RuntimeException(null as String?)
    val result = ErrorSanitizer.sanitize(ex)
    assertTrue(result.length <= ErrorSanitizer.MAX_LENGTH)
  }

  // --- Empty message ---

  @Test
  fun `empty message is handled gracefully without crash`() {
    val result = ErrorSanitizer.sanitize(RuntimeException(""))
    // Should produce "RuntimeException: " — still valid
    assertContains(result, "RuntimeException")
  }

  @Test
  fun `empty message result within max length`() {
    val result = ErrorSanitizer.sanitize(RuntimeException(""))
    assertTrue(result.length <= ErrorSanitizer.MAX_LENGTH)
  }

  // --- Path redaction (Unix) ---

  @Test
  fun `unix absolute path is redacted`() {
    val ex = IllegalStateException("file not found: /Users/alice/data/iris.parquet")
    val result = ErrorSanitizer.sanitize(ex)
    assertFalse(result.contains("/Users/alice/data/iris.parquet"), "Path should be redacted, got: $result")
    assertContains(result, "<path>")
  }

  @Test
  fun `unix absolute path redaction preserves non-path content`() {
    val ex = IllegalStateException("file not found: /Users/alice/data/iris.parquet")
    val result = ErrorSanitizer.sanitize(ex)
    assertContains(result, "file not found")
  }

  // --- Path redaction (Windows) ---

  @Test
  fun `windows absolute path is redacted`() {
    val ex = RuntimeException("can't open C:\\Users\\bob\\data\\x.txt")
    val result = ErrorSanitizer.sanitize(ex)
    assertFalse(
      result.contains("C:\\Users\\bob\\data\\x.txt"),
      "Windows path should be redacted, got: $result"
    )
    assertContains(result, "<path>")
  }

  // --- IPv4 redaction ---

  @Test
  fun `ipv4 address is redacted`() {
    val ex = RuntimeException("can't connect to 192.168.1.1")
    val result = ErrorSanitizer.sanitize(ex)
    assertFalse(result.contains("192.168.1.1"), "IPv4 should be redacted, got: $result")
    assertContains(result, "<ip>")
  }

  @Test
  fun `ipv4 redaction preserves surrounding text`() {
    val ex = RuntimeException("can't connect to 192.168.1.1")
    val result = ErrorSanitizer.sanitize(ex)
    assertContains(result, "can't connect to")
  }

  // --- Hex hash redaction ---

  @Test
  fun `long hex hash is redacted`() {
    val ex = RuntimeException("checksum mismatch: 0123456789abcdef0123456789abcdef")
    val result = ErrorSanitizer.sanitize(ex)
    assertFalse(
      result.contains("0123456789abcdef0123456789abcdef"),
      "Hex hash should be redacted, got: $result"
    )
    assertContains(result, "<hash>")
  }

  @Test
  fun `exactly 16 char hex hash is redacted`() {
    val ex = RuntimeException("hash: 0123456789abcdef")
    val result = ErrorSanitizer.sanitize(ex)
    assertFalse(result.contains("0123456789abcdef"), "16-char hex hash should be redacted, got: $result")
    assertContains(result, "<hash>")
  }

  @Test
  fun `short hex string under 16 chars is NOT redacted`() {
    val ex = RuntimeException("code: abc123")
    val result = ErrorSanitizer.sanitize(ex)
    assertContains(result, "abc123", message = "Short hex should not be redacted, got: $result")
    assertFalse(result.contains("<hash>"), "No hash placeholder expected, got: $result")
  }

  @Test
  fun `15 char hex string is NOT redacted`() {
    val ex = RuntimeException("id: 0123456789abcde")
    val result = ErrorSanitizer.sanitize(ex)
    assertContains(result, "0123456789abcde", message = "15-char hex should not be redacted, got: $result")
  }

  // --- Length cap ---

  @Test
  fun `very long message is truncated to max length`() {
    val longMsg = "x".repeat(300)
    val result = ErrorSanitizer.sanitize(RuntimeException(longMsg))
    assertTrue(result.length <= ErrorSanitizer.MAX_LENGTH, "Expected <= ${ErrorSanitizer.MAX_LENGTH}, got ${result.length}")
  }

  @Test
  fun `truncated message ends with ellipsis`() {
    val longMsg = "x".repeat(300)
    val result = ErrorSanitizer.sanitize(RuntimeException(longMsg))
    assertTrue(result.endsWith("..."), "Truncated result should end with '...', got: $result")
  }

  @Test
  fun `message just at max length is not truncated`() {
    // Construct a message such that "RuntimeException: <msg>" is exactly MAX_LENGTH.
    val prefix = "RuntimeException: "
    val exactMsg = "a".repeat(ErrorSanitizer.MAX_LENGTH - prefix.length)
    val result = ErrorSanitizer.sanitize(RuntimeException(exactMsg))
    assertFalse(result.endsWith("..."), "Should not truncate when exactly at limit, got: $result")
  }

  // --- Stack trace never leaks ---

  @Test
  fun `output does not contain stack frame markers`() {
    val ex = buildDeepException(depth = 20)
    val result = ErrorSanitizer.sanitize(ex)
    assertFalse(result.contains("at java."), "Stack trace leaked 'at java.', got: $result")
    assertFalse(result.contains("at kotlin."), "Stack trace leaked 'at kotlin.', got: $result")
    assertFalse(result.contains("at org.jetbrains"), "Stack trace leaked 'at org.jetbrains', got: $result")
    assertFalse(result.contains(".kt:"), "Stack trace leaked '.kt:', got: $result")
    assertFalse(result.contains(".java:"), "Stack trace leaked '.java:', got: $result")
  }

  @Test
  fun `output does not contain fully qualified class names from stack`() {
    val ex = RuntimeException("test error")
    val stackLine = ex.stackTrace.firstOrNull()?.toString() ?: ""
    assertTrue(stackLine.isNotEmpty(), "Test setup: exception must have a stack trace")
    val result = ErrorSanitizer.sanitize(ex)
    // The first stack frame class should not appear verbatim in the sanitized output
    val frameClass = ex.stackTrace.firstOrNull()?.className ?: ""
    if (frameClass.isNotEmpty()) {
      assertFalse(result.contains(frameClass), "Stack frame class leaked into output, got: $result")
    }
  }

  // --- Cause not traversed ---

  @Test
  fun `secret from cause exception is not included in output`() {
    val cause = IllegalArgumentException("inner /Users/root/secret")
    val outer = RuntimeException("outer", cause)
    val result = ErrorSanitizer.sanitize(outer)
    assertFalse(
      result.contains("/Users/root/secret"),
      "Cause message secret path should not appear in sanitized output, got: $result"
    )
  }

  @Test
  fun `top level message is present even when cause exists`() {
    val cause = IllegalArgumentException("cause detail")
    val outer = RuntimeException("outer message", cause)
    val result = ErrorSanitizer.sanitize(outer)
    assertContains(result, "outer message")
  }

  @Test
  fun `cause message text does not appear in output`() {
    val cause = IllegalArgumentException("cause-specific-detail-xyz")
    val outer = RuntimeException("outer message", cause)
    val result = ErrorSanitizer.sanitize(outer)
    assertFalse(
      result.contains("cause-specific-detail-xyz"),
      "Cause detail should not appear in output, got: $result"
    )
  }

  // --- Multiple redactions in one message ---

  @Test
  fun `multiple paths in one message are all redacted`() {
    val ex = RuntimeException("failed reading /tmp/a.txt and /home/user/b.txt")
    val result = ErrorSanitizer.sanitize(ex)
    assertFalse(result.contains("/tmp/a.txt"), "First path not redacted, got: $result")
    assertFalse(result.contains("/home/user/b.txt"), "Second path not redacted, got: $result")
  }

  @Test
  fun `both ip and path in one message are both redacted`() {
    val ex = RuntimeException("connect 10.0.0.1 read /etc/hosts")
    val result = ErrorSanitizer.sanitize(ex)
    assertFalse(result.contains("10.0.0.1"), "IP not redacted, got: $result")
    assertFalse(result.contains("/etc/hosts"), "Path not redacted, got: $result")
  }

  // --- C1 control characters / newlines ---

  @Test
  fun `C1 CSI U+009B is stripped`() {
    // U+009B is the C1 equivalent of ESC [; terminals with C1 enabled interpret it as CSI.
    val ex = RuntimeException("\u009B2J;H31mFAKE")
    val result = ErrorSanitizer.sanitize(ex)
    assertFalse(result.contains("\u009B"), "C1 CSI should be stripped, got: $result")
  }

  @Test
  fun `newline in message is collapsed and trimmed`() {
    val ex = RuntimeException("line1\nline2\r\nline3")
    val result = ErrorSanitizer.sanitize(ex)
    assertFalse(result.contains("\n"), "Newline should be replaced with space, got: $result")
    assertFalse(result.contains("\r"), "Carriage return should be replaced with space, got: $result")
    assertContains(result, "line1 line2 line3")
  }

  // --- IPv6 leading-:: forms ---

  @Test
  fun `ipv6 loopback double-colon-1 is redacted`() {
    val ex = RuntimeException("connect refused from ::1 port 80")
    val result = ErrorSanitizer.sanitize(ex)
    assertFalse(result.contains("::1"), "IPv6 loopback should be redacted, got: $result")
    assertContains(result, "<ip>")
  }

  @Test
  fun `ipv6 link-local fe80 is redacted`() {
    val ex = RuntimeException("route via fe80::1 failed")
    val result = ErrorSanitizer.sanitize(ex)
    assertFalse(result.contains("fe80::1"), "IPv6 link-local should be redacted, got: $result")
    assertContains(result, "<ip>")
  }

  // --- Helpers ---

  private fun buildDeepException(depth: Int): RuntimeException {
    if (depth <= 0) return RuntimeException("deep error at base")
    return try {
      buildDeepException(depth - 1)
    } catch (e: RuntimeException) {
      RuntimeException("depth $depth", e)
    }
  }
}
