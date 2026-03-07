package org.jetbrains.ifed.dataset.api

import kotlinx.serialization.Serializable
import kotlin.time.Duration

@JvmInline
value class DatasetRecord(
  val fields: Map<String, Any?>
)

@Serializable
data class RetentionPolicy(
  val maxSizeBytes: Long? = null,
  val maxAge: Duration? = null,
  val maxWriteRpm: Long? = null, // records per minute
)

@Serializable
data class DatasetIdentity(
  val name: String,
  val version: String,
)

@Serializable
data class DatasetMetadata(
  val id: DatasetIdentity,
  val retention: RetentionPolicy,
  val fields: Map<String, String>,
)

interface DatasetReader : AutoCloseable {
  suspend fun count(): Long
  suspend fun iterate(): Sequence<DatasetRecord>
}

interface DatasetWriter : AutoCloseable {
  suspend fun write(record: DatasetRecord)
}

interface DatasetStorageView {
  fun openToRead(id: DatasetIdentity): DatasetReader
}

interface DatasetStorage : DatasetStorageView, AutoCloseable {
  fun openToWrite(metadata: DatasetMetadata): DatasetWriter
  fun list(): List<DatasetMetadata>
}
