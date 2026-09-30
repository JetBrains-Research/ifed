package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.ChecksumMismatchException
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.*

class PlanArtifactCacheTest {
  @TempDir lateinit var dir: Path

  private open class CountingStorage(private val delegate: ArtifactStorage) : ArtifactStorage by delegate {
    val downloads = AtomicInteger()
    val bytes = AtomicLong()

    override suspend fun download(source: ArtifactReference, target: Path, maxBytes: Long?): Path {
      downloads.incrementAndGet()
      return delegate.download(source, target, maxBytes).also { bytes.addAndGet(Files.size(it)) }
    }
  }

  private fun storage(name: String = "storage") = CountingStorage(createArtifactStorage(
    ArtifactStorageSpec.Fs(Files.createDirectories(dir.resolve(name))),
  ))

  private fun target(name: String) = dir.resolve("attempt-$name")

  private fun cachedFiles(): List<Path> = Files.list(dir.resolve("work")).use { roots ->
    roots.flatMap { Files.list(it) }.toList()
  }

  @Test
  fun `twenty iterations download the plan once instead of twenty times`() = runTest {
    val payload = ByteArray(1024 * 1024) { (it % 251).toByte() }
    storage().use { storage ->
      val ref = storage.write("plan", payload.inputStream())
      PlanArtifactCache(dir.resolve("uncached"), maxBytes = 0).use { cache ->
        repeat(20) { cache.download(storage, ref, target("baseline-$it")) }
      }
      assertEquals(20, storage.downloads.get())
      assertEquals(20L * payload.size, storage.bytes.get())
      storage.downloads.set(0)
      storage.bytes.set(0)
      PlanArtifactCache(dir.resolve("work")).use { cache ->
        repeat(20) {
          val path = cache.download(storage, ref, target("cached-$it"))
          assertContentEquals(payload, Files.readAllBytes(path))
        }
        assertEquals(1, storage.downloads.get())
        assertEquals(payload.size.toLong(), storage.bytes.get())
      }
    }
    Files.list(dir.resolve("work")).use { assertEquals(0L, it.count()) }
  }

  @Test
  fun `attempt copies can change without changing the cached plan`() = runTest {
    storage().use { storage ->
      val ref = storage.write("plan", "original".byteInputStream())
      PlanArtifactCache(dir.resolve("work")).use { cache ->
        val first = cache.download(storage, ref, target("first"))
        Files.writeString(first, "changed by engine")
        val second = cache.download(storage, ref.copy(path = "no-longer-available"), target("second"))
        assertEquals("original", Files.readString(second))
        assertEquals("changed by engine", Files.readString(first))
        assertEquals(1, storage.downloads.get())
      }
    }
  }

  @Test
  fun `a changed checksum at the same path downloads the new plan`() = runTest {
    storage().use { storage ->
      PlanArtifactCache(dir.resolve("work")).use { cache ->
        val first = storage.write("plan", "first".byteInputStream())
        cache.download(storage, first, target("first"))
        val second = storage.write("plan", "second".byteInputStream())
        assertEquals("second", Files.readString(cache.download(storage, second, target("second"))))
        assertEquals(2, storage.downloads.get())
      }
    }
  }

  @Test
  fun `storage identities have separate cache entries`() = runTest {
    storage("one").use { one ->
      storage("two").use { two ->
        val first = one.write("plan", "same".byteInputStream())
        val second = two.write("plan", "same".byteInputStream())
        PlanArtifactCache(dir.resolve("work")).use { cache ->
          cache.download(one, first, target("one"))
          cache.download(two, second, target("two"))
          assertEquals(1, one.downloads.get())
          assertEquals(1, two.downloads.get())
          assertEquals(2, cachedFiles().size)
        }
      }
    }
  }

  @Test
  fun `plans without checksums are downloaded each time`() = runTest {
    storage().use { storage ->
      val ref = storage.write("plan", "data".byteInputStream()).copy(checksum = "")
      PlanArtifactCache(dir.resolve("work")).use { cache ->
        repeat(3) { cache.download(storage, ref, target("$it")) }
        assertEquals(3, storage.downloads.get())
        assertFalse(Files.exists(dir.resolve("work")))
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = ["missing", "changed", "resized"])
  fun `damaged cache entries are downloaded again`(damage: String) = runTest {
    storage().use { storage ->
      val ref = storage.write("plan", "good".byteInputStream())
      PlanArtifactCache(dir.resolve("work")).use { cache ->
        cache.download(storage, ref, target("first"))
        val cached = cachedFiles().single()
        when (damage) {
          "missing" -> Files.delete(cached)
          "changed" -> Files.writeString(cached, "evil")
          "resized" -> Files.writeString(cached, "larger than the original")
        }
        repeat(2) { assertEquals("good", Files.readString(cache.download(storage, ref, target("retry-$it")))) }
        assertEquals(2, storage.downloads.get())
        assertEquals(1, cachedFiles().size)
      }
    }
  }

  @Test
  fun `failed checksum verification leaves no reusable partial plan`() = runTest {
    storage().use { storage ->
      val ref = storage.write("plan", "expected".byteInputStream())
      Files.writeString(dir.resolve("storage/plan"), "wrong")
      PlanArtifactCache(dir.resolve("work")).use { cache ->
        assertFailsWith<ChecksumMismatchException> { cache.download(storage, ref, target("failed")) }
        assertFalse(Files.exists(target("failed")))
        assertFalse(Files.exists(dir.resolve("work")))
        Files.writeString(dir.resolve("storage/plan"), "expected")
        repeat(2) { assertEquals("expected", Files.readString(cache.download(storage, ref, target("retry-$it")))) }
        assertEquals(2, storage.downloads.get())
      }
    }
  }

  @Test
  fun `cancelled download releases waiting requests to fetch a complete plan`() = runTest {
    val started = CompletableDeferred<Unit>()
    val delegate = createArtifactStorage(ArtifactStorageSpec.Fs(Files.createDirectories(dir.resolve("storage"))))
    val attempts = AtomicInteger()
    val storage = object : CountingStorage(delegate) {
      override suspend fun download(source: ArtifactReference, target: Path, maxBytes: Long?): Path {
        if (attempts.incrementAndGet() == 1) {
          Files.writeString(target, "partial")
          started.complete(Unit)
          awaitCancellation()
        }
        return super.download(source, target, maxBytes)
      }
    }
    storage.use {
      val ref = storage.write("plan", "complete".byteInputStream())
      PlanArtifactCache(dir.resolve("work")).use { cache ->
        val first = launch { cache.download(storage, ref, target("cancelled")) }
        started.await()
        assertFalse(Files.exists(dir.resolve("work")))
        val second = async { cache.download(storage, ref, target("waiting")) }
        first.cancelAndJoin()
        assertEquals("complete", Files.readString(second.await()))
        cache.download(storage, ref, target("reused"))
        assertEquals(2, attempts.get())
      }
    }
  }

  @Test
  fun `cache publication verifies bytes even if a downloader skips verification`() = runTest {
    val delegate = createArtifactStorage(ArtifactStorageSpec.Fs(Files.createDirectories(dir.resolve("storage"))))
    val attempts = AtomicInteger()
    val storage = object : CountingStorage(delegate) {
      override suspend fun download(source: ArtifactReference, target: Path, maxBytes: Long?): Path {
        if (attempts.incrementAndGet() == 1) return Files.writeString(target, "corrupt")
        return super.download(source, target, maxBytes)
      }
    }
    storage.use {
      val ref = storage.write("plan", "correct".byteInputStream())
      PlanArtifactCache(dir.resolve("work")).use { cache ->
        assertFailsWith<ChecksumMismatchException> { cache.download(storage, ref, target("bad")) }
        assertEquals(emptyList(), cachedFiles())
        repeat(2) { assertEquals("correct", Files.readString(cache.download(storage, ref, target("good-$it")))) }
        assertEquals(2, attempts.get())
      }
    }
  }

  @Test
  fun `closing one cache does not remove another executors files`() = runTest {
    storage().use { storage ->
      val ref = storage.write("plan", "data".byteInputStream())
      PlanArtifactCache(dir.resolve("work")).use { first ->
        PlanArtifactCache(dir.resolve("work")).use { second ->
          first.download(storage, ref, target("one"))
          second.download(storage, ref, target("two"))
          first.close()
          assertEquals("data", Files.readString(second.download(storage, ref, target("two-again"))))
          assertEquals(2, storage.downloads.get())
          assertEquals(1, cachedFiles().size)
        }
      }
    }
  }

  @Test
  fun `concurrent requests download a shared plan once`() = runTest {
    storage().use { storage ->
      val ref = storage.write("plan", "shared".byteInputStream())
      PlanArtifactCache(dir.resolve("work")).use { cache ->
        val paths = (1..10).map { async { cache.download(storage, ref, target("$it")) } }.awaitAll()
        paths.forEach { assertEquals("shared", Files.readString(it)) }
        assertEquals(10, paths.toSet().size)
        assertEquals(1, storage.downloads.get())
      }
    }
  }

  @Test
  fun `byte budget evicts the least recently used plan`() = runTest {
    storage().use { storage ->
      val refs = listOf("aaaa", "bbbb", "cccc").map { storage.write(it, it.byteInputStream()) }
      PlanArtifactCache(dir.resolve("work"), maxBytes = 8).use { cache ->
        for ((attempt, index) in listOf(0, 1, 0, 2, 0, 1).withIndex()) {
          cache.download(storage, refs[index], target("$attempt"))
          assertTrue(cachedFiles().sumOf { Files.size(it) } <= 8)
        }
        assertEquals(4, storage.downloads.get())
        assertEquals(2, cachedFiles().size)
      }
    }
  }

  @Test
  fun `entry budget bounds small plans too`() = runTest {
    storage().use { storage ->
      PlanArtifactCache(dir.resolve("work"), maxBytes = 100, maxEntries = 2).use { cache ->
        repeat(5) {
          val ref = storage.write("$it", "$it".byteInputStream())
          cache.download(storage, ref, target("$it"))
          assertTrue(cachedFiles().size <= 2)
        }
      }
    }
  }

  @Test
  fun `oversized plans bypass caching without evicting retained plans`() = runTest {
    storage().use { storage ->
      val small = storage.write("small", "small".byteInputStream())
      val large = storage.write("large", "too large".byteInputStream())
      PlanArtifactCache(dir.resolve("work"), maxBytes = 8).use { cache ->
        cache.download(storage, small, target("small"))
        repeat(2) { cache.download(storage, large, target("large-$it")) }
        cache.download(storage, small, target("small-again"))
        assertEquals(3, storage.downloads.get())
        assertEquals(1, cachedFiles().size)
      }
    }
  }

  @Test
  fun `closing is idempotent and prevents new downloads`() = runTest {
    storage().use { storage ->
      val ref = storage.write("plan", "data".byteInputStream())
      val cache = PlanArtifactCache(dir.resolve("work"))
      cache.download(storage, ref, target("first"))
      cache.close()
      cache.close()
      assertFailsWith<IllegalStateException> { cache.download(storage, ref, target("closed")) }
      assertFalse(Files.exists(target("closed")))
      Files.list(dir.resolve("work")).use { assertEquals(0L, it.count()) }
    }
  }
}
