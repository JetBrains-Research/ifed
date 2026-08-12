package org.jetbrains.ifed.dataset.api

@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
annotation class Dataset(
  val name: String,
  val maxSizeBytes: Long = -1,
  val maxAgeHours: Long = -1,
)

interface TypedDatasetWriter<T : Any> : AutoCloseable {
  suspend fun write(record: T)
  val version: String
}

interface DynamicDatasetWriter : AutoCloseable {
  suspend fun write(fields: Map<String, Any?>)
}
