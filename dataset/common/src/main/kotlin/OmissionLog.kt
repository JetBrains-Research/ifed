package org.jetbrains.ifed.dataset.common

import org.slf4j.Logger

// per cause, so one noisy cause cannot silence the diagnostic for another
private const val MAX_WARNINGS_PER_CAUSE = 32

private const val MAX_LOGGED_NAME = 64

internal class OmissionLog(
  private val name: String,
  private val log: Logger,
) {
  private val nullValueFields = HashSet<String>()
  private val unsupportedFields = HashSet<String>()
  private val rejectedNames = HashSet<String>()
  private val overflowShapes = HashSet<String>()
  private val missingFields = HashSet<String>()
  private val uncoercibleFields = HashSet<String>()
  private var nullNameWarned = false
  private var fieldOverflowWarned = false

  fun warnNullValue(field: String) {
    if (!shouldWarn(nullValueFields, field)) return
    log.warn("Dataset '{}' omits field '{}': value is null", name, field)
  }

  fun warnUnsupportedType(field: String, value: Any) {
    val type = value::class.java.name
    if (!shouldWarn(unsupportedFields, "$field:$type")) return
    log.warn("Dataset '{}' omits field '{}': unsupported value type {}", name, field, type)
  }

  fun warnRejectedName(field: String) {
    // this name failed validation, so it may carry control characters or be arbitrarily long
    val safe = sanitizeForLog(field)
    if (!shouldWarn(rejectedNames, safe)) return
    log.warn("Dataset '{}' omits field '{}': name must match {}", name, safe, FIELD_NAME_PATTERN.pattern)
  }

  fun warnNullName() {
    if (nullNameWarned) return
    nullNameWarned = true
    log.warn("Dataset '{}' omits a field: its name is null", name)
  }

  fun warnFieldOverflow(maxFields: Int) {
    if (fieldOverflowWarned) return
    fieldOverflowWarned = true
    log.warn("Dataset '{}' reached the limit of {} fields per record, dropping the surplus", name, maxFields)
  }

  fun warnMissingField(field: String) {
    if (!shouldWarn(missingFields, field)) return
    log.warn("Dataset '{}' skips a record: declared field '{}' is absent or null", name, field)
  }

  fun warnUncoercible(field: String, declared: String, value: Any) {
    val type = value::class.java.name
    if (!shouldWarn(uncoercibleFields, "$field:$type")) return
    log.warn("Dataset '{}' skips a record: field '{}' declared {} got {}", name, field, declared, type)
  }

  fun warnShapeOverflow(version: String, fields: Set<String>, maxShapes: Int) {
    if (!shouldWarn(overflowShapes, version)) return
    log.warn(
      "Dataset '{}' reached the limit of {} field shapes, dropping record with fields {}",
      name, maxShapes, fields,
    )
  }

  // capped: a producer emitting many distinct causes must not grow a set without limit
  private fun shouldWarn(seen: MutableSet<String>, key: String) =
    seen.size < MAX_WARNINGS_PER_CAUSE && seen.add(key)
}

// defense against injection into log lines via a crafted field name; the pattern caps valid names at 64
private fun sanitizeForLog(raw: String): String {
  val end = truncationEnd(raw)
  return buildString(MAX_LOGGED_NAME + 3) {
    for (i in 0 until end) {
      val c = raw[i]
      when {
        c == '\r' -> append("\\r")
        c == '\n' -> append("\\n")
        c == '\t' -> append("\\t")
        c.code < 0x20 || c.code == 0x7f -> append(String.format("\\x%02x", c.code))
        isControlChar(c.code) -> append(String.format("\\u%04x", c.code))
        else -> append(c)
      }
    }
    if (raw.length > end) append("...")
  }
}

// never split a surrogate pair: a lone surrogate breaks the UTF-8 encoding of the log line
private fun truncationEnd(raw: String): Int {
  if (raw.length <= MAX_LOGGED_NAME) return raw.length
  val last = MAX_LOGGED_NAME - 1
  return if (raw[last].isHighSurrogate() && raw[MAX_LOGGED_NAME].isLowSurrogate()) last else MAX_LOGGED_NAME
}

// mirrors AssignerService.hasControlChars and FleetBrowseRenderer.isControlChar
private fun isControlChar(code: Int) =
  code < 0x20 || code == 0x7f || code in 0x80..0x9f || code == 0x2028 || code == 0x2029
