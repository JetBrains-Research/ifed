package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.api.localArtifactIO
import org.jetbrains.ifed.artifactStorage.factory.ChecksumMismatchException
import org.jetbrains.ifed.common.std.deleteRecursivelyNoFollow
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest

internal class PlanArtifactCache(
  private val workDir: Path,
  private val maxBytes: Long = 512L * 1024 * 1024,
  private val maxEntries: Int = 64,
) : AutoCloseable {
  private data class Key(val storage: ArtifactStorageSpec, val checksum: String)
  private data class Entry(val path: Path, val bytes: Long)

  private val mutex = Mutex()
  private val entries = LinkedHashMap<Key, Entry>(16, 0.75f, true)
  private var directory: Path? = null
  private var closed = false

  init {
    require(maxBytes >= 0 && maxEntries > 0)
  }

  suspend fun download(storage: ArtifactStorage, ref: ArtifactReference, target: Path): Path = mutex.withLock {
    check(!closed) { "Plan cache is closed" }
    if (maxBytes == 0L || !SHA256.matches(ref.checksum)) {
      return@withLock storage.download(ref, target)
    }
    val key = Key(storage.accessStorage, ref.checksum)
    withContext(Dispatchers.IO) {
      entries[key]?.let { entry ->
        if (Files.isRegularFile(entry.path, NOFOLLOW_LINKS) && Files.size(entry.path) == entry.bytes &&
          copyAndChecksum(entry.path, target) == ref.checksum) {
          return@withContext target
        }
        Files.deleteIfExists(entry.path)
        entries.remove(key)
      }

      storage.download(ref, target)
      val size = Files.size(target)
      if (size > maxBytes) return@withContext target
      while (entries.size >= maxEntries || entries.values.sumOf { it.bytes } > maxBytes - size) {
        val oldest = entries.entries.first()
        Files.deleteIfExists(oldest.value.path)
        entries.remove(oldest.key)
      }
      val root = directory ?: Files.createTempDirectory(Files.createDirectories(workDir), "plans-")
        .also { directory = it }
      val staging = Files.createTempFile(root, "plan-", ".part")
      AutoCloseable { Files.deleteIfExists(staging) }.use {
        val actual = copyAndChecksum(target, staging)
        if (actual != ref.checksum) throw ChecksumMismatchException(ref.path, ref.checksum, actual)
        currentCoroutineContext().ensureActive()
        val completed = staging.resolveSibling(staging.fileName.toString().removeSuffix(".part"))
        Files.move(staging, completed)
        entries[key] = Entry(completed, size)
      }
      target
    }
  }

  private suspend fun copyAndChecksum(source: Path, target: Path): String = localArtifactIO {
    val digest = MessageDigest.getInstance("SHA-256")
    DigestInputStream(Files.newInputStream(source), digest).use { input ->
      Files.newOutputStream(target).buffered().use { output ->
        val buffer = ByteArray(ArtifactStorage.BUFFER_SIZE)
        while (true) {
          currentCoroutineContext().ensureActive()
          val count = input.read(buffer)
          if (count < 0) break
          output.write(buffer, 0, count)
        }
      }
    }
    digest.digest().toHexString()
  }

  override fun close(): Unit = runBlocking {
    mutex.withLock {
      closed = true
      withContext(Dispatchers.IO) {
        directory?.let(::deleteRecursivelyNoFollow)
        directory = null
        entries.clear()
      }
    }
  }

  private companion object {
    val SHA256 = Regex("[0-9a-f]{64}")
  }
}
