package org.jetbrains.ifed.dataset.api

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import java.time.Duration

@JvmInline
value class DatasetRecord(
  val fields: Map<String, Any?>
)

private object DurationSerializer : KSerializer<Duration> {
  override val descriptor = PrimitiveSerialDescriptor("Duration", PrimitiveKind.LONG)
  override fun serialize(encoder: Encoder, value: Duration) = encoder.encodeLong(value.toMillis())
  override fun deserialize(decoder: Decoder): Duration = Duration.ofMillis(decoder.decodeLong())
}

@Serializable
data class RetentionPolicy(
  val maxSizeBytes: Long? = null,
  @Serializable(with = DurationSerializer::class)
  val maxAge: Duration? = null,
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
