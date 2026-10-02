package org.jetbrains.ifed.artifactStorage.factory

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.common.std.RetryableFailure
import java.io.InputStream
import java.time.Duration
import kotlin.io.path.div

class FsStorageException(message: String, cause: Throwable?) : RuntimeException(message, cause), RetryableFailure {
  override val transient = true
}

class FileStorage(val spec: ArtifactStorageSpec.Fs) : ArtifactStorage {
  override val accessStorage = spec

  private fun resolveSecure(path: String): java.io.File {
    val rootCanonical = spec.rootDir.toFile().canonicalFile
    val targetFile = (spec.rootDir / path).toFile().canonicalFile
    require(targetFile.toPath().startsWith(rootCanonical.toPath())) {
      "Path traversal detected: $path escapes root directory"
    }
    return targetFile
  }

  override suspend fun read(ref: ArtifactReference): InputStream = try {
    withContext(Dispatchers.IO) {
      val targetFile = resolveSecure(ref.path)
      if (!targetFile.isFile) throw NoSuchElementException("Artifact not found: ${ref.path}")
      targetFile.inputStream()
    }
  } catch (e: CancellationException) {
    throw e
  } catch (e: IllegalArgumentException) {
    // resolveSecure rejects a traversing path from inside this try; that verdict is permanent
    throw e
  } catch (e: NoSuchElementException) {
    throw e
  } catch (e: Exception) {
    throw FsStorageException("Failed to read artifact from FS storage ($spec): ${ref.path}", e)
  }

  override suspend fun write(path: String, content: InputStream) = try {
    withContext(Dispatchers.IO) {
      val targetFile = resolveSecure(path)
      targetFile.parentFile.mkdirs()
      targetFile.outputStream().use { output ->
        content.copyTo(output)
      }
      ArtifactReference(path = path, checksum = "")
    }
  } catch (e: CancellationException) {
    throw e
  } catch (e: IllegalArgumentException) {
    // resolveSecure rejects a traversing path from inside this try; that verdict is permanent
    throw e
  } catch (e: Exception) {
    throw FsStorageException("Failed to write artifact to FS storage ($spec): $path", e)
  }

  override suspend fun readAccess(ref: ArtifactReference, duration: Duration) = ref

  override suspend fun writeAccess(path: String, duration: Duration): String {
    resolveSecure(path) // reject here, not only when the upload runs
    return path
  }
}
