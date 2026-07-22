package org.jetbrains.ifed.driver.api.http

private const val MAX_TASK_ID_LEN = 256
// Dotless: a dotless id can never be "." or "..", so path traversal is closed by the charset alone.
private val TASK_ID_PATTERN = Regex("^[A-Za-z0-9_-]+$")

// Maps to HTTP 400 at the route and to a clean CLI error locally.
class InvalidTaskIdException(message: String) : IllegalArgumentException(message)

// Authoritative taskId rule — reached identically by local (in-process DriverCore) and remote (HTTP route).
fun validateTaskId(id: String) {
  if (id.length > MAX_TASK_ID_LEN) throw InvalidTaskIdException("taskId length must be <= $MAX_TASK_ID_LEN")
  if (!TASK_ID_PATTERN.matches(id)) throw InvalidTaskIdException("taskId must match ${TASK_ID_PATTERN.pattern} (non-empty, chars A-Za-z0-9_-)")
}
