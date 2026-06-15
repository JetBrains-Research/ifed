package org.jetbrains.ifed.executor.core

import org.jetbrains.ifed.engine.api.server.TaskEnvironmentFactory
import org.jetbrains.ifed.executor.api.Catalog
import org.jetbrains.ifed.executor.api.ExecutorApi

class ExecutorCore(envFactory: TaskEnvironmentFactory): ExecutorApi {
  private val catalog = Catalog(
    dependencies = envFactory.dependencies(),
  )
  override suspend fun catalog(): Catalog = catalog
}
