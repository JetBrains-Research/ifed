package org.jetbrains.ifed.agent.api

import org.jetbrains.ifed.dataset.api.TypedDatasetWriter
import kotlin.reflect.KClass

interface AgentApi : AutoCloseable {
  fun <T : Any> dataset(clazz: KClass<T>): TypedDatasetWriter<T>
  fun start()
  suspend fun stop()
}

inline fun <reified T : Any> AgentApi.dataset(): TypedDatasetWriter<T> = dataset(T::class)
