package org.jetbrains.ifed.artifactStorage.api

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class ArtifactGroupDownloadTest {
  @TempDir lateinit var tmp: Path

  private fun group(size: Int) = ArtifactGroupReference(
    "states", (0 until size).map { ArtifactReference(it.toString(), "") },
  )

  @ParameterizedTest
  @ValueSource(ints = [3, 8])
  fun `workers bound transfers preserve order and continue while an earlier transfer waits`(limit: Int) = runBlocking {
    withTimeout(10_000) {
      val size = 21
      val storage = ControlledStorage(size)
      val result = async {
        if (limit == ArtifactGroupReference.DEFAULT_DOWNLOAD_CONCURRENCY) {
          group(size).download(storage, tmp, maxBytes = 123)
        } else {
          group(size).download(storage, tmp, maxBytes = 123, maxConcurrency = limit)
        }
      }
      val first = List(limit) { storage.started.receive() }
      assertEquals(limit, storage.active.get())
      storage.gates[first.last()].complete(Unit)
      assertEquals(limit, storage.started.receive())
      assertEquals(limit, storage.active.get())
      storage.gates.forEach { it.complete(Unit) }
      val paths = result.await()
      assertEquals((0 until size).map { tmp.resolve("agent_state_$it.bin") }, paths)
      paths.forEachIndexed { index, path -> assertEquals("states/$index", Files.readString(path)) }
      assertEquals(limit, storage.peak.get())
      assertEquals(size, storage.limits.size)
      assertTrue(storage.limits.values.all { it == 123L })
      assertEquals(0, storage.active.get())
    }
  }

  @Test
  fun `cancellation stops workers without starting queued transfers`() = runBlocking {
    withTimeout(10_000) {
      val storage = ControlledStorage(21)
      val result = async { group(21).download(storage, tmp, maxConcurrency = 3) }
      repeat(3) { storage.started.receive() }
      result.cancelAndJoin()
      assertEquals(0, storage.active.get())
      assertEquals(3, storage.limits.size)
    }
  }

  @Test
  fun `a failed transfer cancels siblings and preserves the original failure`() = runBlocking {
    withTimeout(10_000) {
      supervisorScope {
        val storage = ControlledStorage(21)
        val result = async { group(21).download(storage, tmp, maxConcurrency = 3) }
        val first = List(3) { storage.started.receive() }
        val failure = IllegalStateException("failed download")
        storage.gates[first.first()].completeExceptionally(failure)
        assertEquals(failure.message, assertThrows<IllegalStateException> { result.await() }.message)
        assertEquals(0, storage.active.get())
        assertEquals(3, storage.limits.size)
      }
    }
  }

  @Test
  fun `empty groups return no paths and invalid limits fail before downloading`() = runBlocking {
    val storage = ControlledStorage(0)
    assertEquals(emptyList<Path>(), group(0).download(storage, tmp))
    for (limit in listOf(0, -1)) {
      assertThrows<IllegalArgumentException> { group(0).download(storage, tmp, maxConcurrency = limit) }
    }
    assertTrue(storage.limits.isEmpty())
  }

  private class ControlledStorage(size: Int) : ArtifactStorage {
    val started = Channel<Int>(Channel.UNLIMITED)
    val gates = List(size) { CompletableDeferred<Unit>() }
    val active = AtomicInteger()
    val peak = AtomicInteger()
    val limits = ConcurrentHashMap<String, Long>()
    override val accessStorage = ArtifactStorageSpec.Http("http://mock")

    override suspend fun download(source: ArtifactReference, target: Path, maxBytes: Long?): Path {
      val concurrent = active.incrementAndGet()
      peak.accumulateAndGet(concurrent, ::maxOf)
      try {
        check(limits.putIfAbsent(source.path, maxBytes ?: -1L) == null)
        val index = source.path.substringAfterLast('/').toInt()
        started.send(index)
        gates[index].await()
        Files.writeString(target, source.path)
        return target
      } finally {
        active.decrementAndGet()
      }
    }

    override suspend fun read(ref: ArtifactReference): InputStream = error("unexpected read")
    override suspend fun write(path: String, content: InputStream): ArtifactReference = error("unexpected write")
    override suspend fun readAccess(ref: ArtifactReference, duration: Duration) = ref
    override suspend fun writeAccess(path: String, duration: Duration) = path
  }
}
