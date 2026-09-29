package org.jetbrains.ifed.common.std

fun Iterable<AutoCloseable>.closeAll() {
  var failure: Throwable? = null
  for (resource in this) {
    try {
      resource.close()
    } catch (error: Throwable) {
      if (failure == null) failure = error
      else if (error !== failure) failure.addSuppressed(error)
    }
  }
  failure?.let { throw it }
}

class ResourceScope : AutoCloseable {
  private val resources = mutableListOf<AutoCloseable>()
  private var closed = false

  fun <T : AutoCloseable> open(acquire: () -> T): T {
    check(!closed) { "Resource scope is closed" }
    val resource = acquire()
    try {
      resources.add(resource)
      return resource
    } catch (error: Throwable) {
      resource.use { throw error }
    }
  }

  override fun close() {
    if (closed) return
    closed = true
    try {
      resources.asReversed().closeAll()
    } finally {
      resources.clear()
    }
  }
}
