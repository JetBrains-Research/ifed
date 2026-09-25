package org.jetbrains.ifed.artifactStorage.factory

import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactGroupReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.api.MaxDownloadSizeExceededException
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

class DownloadByteCapTest {
  @TempDir
  lateinit var tmp: Path

  @Test
  fun overCapThrows() = runTest {
    val storage = CountingStorage(ByteArray(2048))
    val target = tmp.resolve("out.bin")
    assertThrows<MaxDownloadSizeExceededException> {
      storage.download(ArtifactReference("k", ""), target, maxBytes = 1024)
    }
    assertFalse(Files.exists(target))
  }

  @Test
  fun overCapNotRetriedAsTransient() = runTest {
    val storage = CountingStorage(ByteArray(2048))
    assertThrows<MaxDownloadSizeExceededException> {
      storage.download(ArtifactReference("k", ""), tmp.resolve("out.bin"), maxBytes = 1024)
    }
    assertEquals(1, storage.reads.get())
  }

  @Test
  fun underCapDownloadsNormally() = runTest {
    val content = ByteArray(512) { it.toByte() }
    val storage = CountingStorage(content)
    val target = tmp.resolve("out.bin")
    storage.download(ArtifactReference("k", ""), target, maxBytes = 1024)
    assertArrayEquals(content, Files.readAllBytes(target))
  }

  @Test
  fun nullCapUnchangedBehavior() = runTest {
    val content = ByteArray(4096) { it.toByte() }
    val storage = CountingStorage(content)
    val target = tmp.resolve("out.bin")
    storage.download(ArtifactReference("k", ""), target)
    assertArrayEquals(content, Files.readAllBytes(target))
  }

  @Test
  fun maxDownloadSizeExceededExceptionIsNotTransient() {
    assertFalse(MaxDownloadSizeExceededException("x").transient)
  }

  @Test
  fun overCapWithChecksumStorageThrows() = runTest {
    val root = Files.createDirectory(tmp.resolve("root"))
    val checksummed = ChecksumAwareStorage(FileStorage(ArtifactStorageSpec.Fs(rootDir = root)))
    val ref = checksummed.write("big.bin", ByteArray(2048).inputStream())
    val target = tmp.resolve("out.bin")
    assertThrows<MaxDownloadSizeExceededException> {
      checksummed.download(ref, target, maxBytes = 1024)
    }
    assertFalse(Files.exists(target))
  }

  @Test
  fun groupDownloadAppliesCapToEachState() = runTest {
    val storage = CountingStorage(ByteArray(1025))
    val group = ArtifactGroupReference("", listOf(ArtifactReference("k", "")))
    assertThrows<MaxDownloadSizeExceededException> {
      group.download(storage, tmp, maxBytes = 1024)
    }
    assertEquals(1, storage.reads.get())
    assertFalse(Files.exists(tmp.resolve("agent_state_0.bin")))
  }

  @Test
  fun groupDownloadAcceptsExactLimit() = runTest {
    val content = ByteArray(1024)
    val storage = CountingStorage(content)
    val group = ArtifactGroupReference("", listOf(ArtifactReference("k", ""), ArtifactReference("j", "")))
    val paths = group.download(storage, tmp, maxBytes = 1024)
    assertEquals(2, paths.size)
    paths.forEach { assertArrayEquals(content, Files.readAllBytes(it)) }
  }

  private class CountingStorage(private val content: ByteArray) : ArtifactStorage {
    val reads = AtomicInteger(0)
    override val accessStorage = ArtifactStorageSpec.Http("http://mock")

    override suspend fun read(ref: ArtifactReference): InputStream {
      reads.incrementAndGet()
      return content.inputStream()
    }

    override suspend fun write(path: String, content: InputStream): ArtifactReference =
      ArtifactReference(path, "")

    override suspend fun readAccess(ref: ArtifactReference, duration: Duration) = ref
    override suspend fun writeAccess(path: String, duration: Duration) = path
  }
}
