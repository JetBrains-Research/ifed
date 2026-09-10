package org.jetbrains.ifed.artifactStorage.api

object StorageStatus {
  // HTTP statuses where the same request can succeed on a later attempt.
  val RETRIABLE = setOf(408, 429, 500, 502, 503, 504)
}
