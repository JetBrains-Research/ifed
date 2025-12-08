package org.jetbrains.ifed.dataset.chronicleQueue

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import net.openhft.chronicle.queue.ChronicleQueue
import net.openhft.chronicle.queue.impl.single.SingleChronicleQueueBuilder
import org.jetbrains.ifed.dataset.api.*
import kotlin.io.path.Path

class ChronicleQueueDatasetStorage : DatasetStorage {
  override fun openToRead(datasetUri: String): DatasetReader {
    val path = Path(datasetUri)
    val queue = SingleChronicleQueueBuilder.binary(path).build()
    return ChronicleQueueDatasetReader(queue)
  }

  override fun openToWrite(datasetUri: String): DatasetWriter {
    val path = Path(datasetUri)
    val queue = SingleChronicleQueueBuilder.binary(path).build()
    return ChronicleQueueDatasetWriter(queue)
  }
}

class ChronicleQueueDatasetReader(private val queue: ChronicleQueue) : DatasetReader {
  private val tailer = ThreadLocal.withInitial { queue.createTailer() }

  override suspend fun count(): Long {
    val firstIndex = queue.firstIndex()
    val lastIndex = queue.lastIndex()
    // If the queue is empty, the firstIndex and lastIndex will be special sentinel values
    // firstIndex will be Long.MIN_VALUE + 1 when empty
    // lastIndex will be Long.MIN_VALUE when empty
    return if (firstIndex > lastIndex) 0 else lastIndex - firstIndex + 1
  }

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun iterate() = sequence {
    var bytes: ByteArray? = null
    while (tailer.get().readDocument { bytes = it.bytes().toByteArray() }) {
      val serializable = ProtoBuf.decodeFromByteArray(SerializableDatasetRecord.serializer(), bytes!!)
      yield(serializable.toDatasetRecord())
    }
  }
}

class ChronicleQueueDatasetWriter(queue: ChronicleQueue) : DatasetWriter {
  private val appender = ThreadLocal.withInitial { queue.createAppender() }

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun write(record: DatasetRecord) {
    val serializable = record.toSerializable()
    val proto = ProtoBuf.encodeToByteArray(SerializableDatasetRecord.serializer(), serializable)
    appender.get().writeBytes { bytes -> bytes.write(proto) }
  }
}

// todo: add cleanup by size / time
