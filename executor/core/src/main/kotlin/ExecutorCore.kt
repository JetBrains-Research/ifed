package org.jetbrains.ifed.executor.core

import org.jetbrains.ifed.engine.api.server.TaskEnvironmentFactory
import org.jetbrains.ifed.executor.api.Catalog
import org.jetbrains.ifed.executor.api.ExecutorApi

class ExecutorCore(private val envFactory: TaskEnvironmentFactory): ExecutorApi {
  // resolved on first ask, not at construction: it probes the venv, which a local
  // simulator only builds once it starts
  private val catalog by lazy { Catalog(dependencies = envFactory.dependencies()) }

  override suspend fun catalog(): Catalog = catalog
}
