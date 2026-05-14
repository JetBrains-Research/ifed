package org.jetbrains.ifed.dataset.api

import kotlinx.serialization.Serializable
import java.security.MessageDigest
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
) {
  init {
    if (name.startsWith("__")) {
      require(SAFE_SEGMENT.matches(name)) { "Invalid internal dataset name: '$name'" }
    } else {
      require(DATASET_NAME.matches(name)) {
        "Dataset name '$name' must be PascalCase (start with uppercase, e.g. 'Iris', 'TrainData')"
      }
    }
    require(SAFE_SEGMENT.matches(version)) { "Invalid dataset version: '$version'" }
  }

  companion object {
    private val DATASET_NAME = Regex("^[A-Z][a-zA-Z0-9]{0,127}$")
    private val SAFE_SEGMENT = Regex("^[a-zA-Z0-9_][a-zA-Z0-9._-]{0,127}$")

    fun of(name: String, fields: Map<String, String>): DatasetIdentity {
      return DatasetIdentity(name, computeVersion(fields))
    }
    private fun computeVersion(fields: Map<String, String>): String {
      val input = fields.entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value}" }
      val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
      return digest.take(8).joinToString("") { "%02x".format(it) }
    }
  }
}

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
  fun metadata(id: DatasetIdentity): DatasetMetadata =
    DatasetMetadata(id = id, retention = RetentionPolicy(), fields = emptyMap())
}

interface DatasetStorage : DatasetStorageView, AutoCloseable {
  fun openToWrite(metadata: DatasetMetadata): DatasetWriter
  fun list(): List<DatasetMetadata>
}
