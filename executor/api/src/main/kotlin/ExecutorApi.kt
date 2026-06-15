package org.jetbrains.ifed.executor.api

interface ExecutorApi {
  suspend fun catalog(): Catalog
}
