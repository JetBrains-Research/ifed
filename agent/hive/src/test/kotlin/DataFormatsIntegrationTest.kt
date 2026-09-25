package org.jetbrains.ifed.agent.hive

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetMetadata
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorage
import org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorageContext
import org.jetbrains.ifed.dataset.common.canonicalTypeName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals

@Timeout(30)
class DataFormatsIntegrationTest {
  @Test
  fun `five dataset sources preserve schema rows and totals`(@TempDir dir: Path) {
    val values = listOf(6.25f, -2.0f, 0.5f)
    val fields = mapOf("value" to "kotlin.Float")
    val parquet = dir.resolve("values.parquet")
    writeParquet(parquet) {
      floatField("value")
      values.forEach { row("value" to it) }
    }

    val header = """{"value":{"dtype":"F32","shape":[3],"data_offsets":[0,12]}}"""
      .let { it.padEnd((it.length + 7) / 8 * 8) }.toByteArray()
    val buffer = ByteBuffer.allocate(8 + header.size + 12).order(ByteOrder.LITTLE_ENDIAN)
    buffer.putLong(header.size.toLong()).put(header)
    values.forEach { buffer.putFloat(it) }
    Files.write(dir.resolve("values.safetensors"), buffer.array())

    val store = dir.resolve("stored")
    val metadata = DatasetMetadata(DatasetIdentity.of("Stored", fields), RetentionPolicy(), fields)
    ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(store)).use { storage ->
      storage.openToWrite(metadata).use { writer ->
        runBlocking { values.forEach { writer.write(DatasetRecord(mapOf("value" to it))) } }
      }
    }

    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val endpoint = "/${UUID.randomUUID()}/values.parquet"
    val requests = AtomicInteger()
    server.createContext(endpoint) { exchange ->
      requests.incrementAndGet()
      val bytes = Files.readAllBytes(parquet)
      exchange.sendResponseHeaders(200, bytes.size.toLong())
      exchange.responseBody.use { it.write(bytes) }
    }
    val url = "http://127.0.0.1:${server.address.port}$endpoint"
    val validator = DatasetDownloader.hostValidator
    try {
      DatasetDownloader.hostValidator = { address ->
        if (!address.isLoopbackAddress) validator(address)
      }
      server.start()
      val yaml = """
        - population: /test/formats
          datasets:
            - name: Inline
              schema: { value: float32 }
              values: [{ value: 6.25 }, { value: -2.0 }, { value: 0.5 }]
            - name: Parquet
              path: values.parquet
            - name: Url
              url: "$url"
            - name: Safe
              path: values.safetensors
            - name: Stored
              path: stored
              format: ifed
      """.trimIndent()
      val datasets = yaml.byteInputStream().use { parseAgents(it, dir).single().datasets }
      assertEquals(listOf("Inline", "Parquet", "Url", "Safe", "Stored"), datasets.map { it.name })
      for (dataset in datasets) {
        assertEquals(fields, dataset.schema.mapValues { canonicalTypeName(it.value) }, dataset.name)
        val actual = dataset.records.map { (it.getValue("value") as Number).toFloat() }
        assertEquals(values, actual, dataset.name)
        assertEquals(4.75f, actual.sum(), dataset.name)
      }
      assertEquals(1, requests.get(), "URL source must use the HTTP reader")
    } finally {
      DatasetDownloader.hostValidator = validator
      server.stop(0)
      Files.deleteIfExists(DatasetDownloader.cachePathFor(url))
    }
  }
}
