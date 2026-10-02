package org.jetbrains.ifed.agent.core

internal fun closeResources(resources: Iterable<AutoCloseable>) {
  var failure: Throwable? = null
  for (resource in resources) {
    try { resource.close() } catch (error: Throwable) {
      if (failure == null) failure = error
      else if (failure !== error) failure.addSuppressed(error)
    }
  }
  failure?.let { throw it }
}
