package org.jetbrains.ifed.artifactStorage.factory

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.common.std.RetryableFailure
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.time.Duration

class ChecksumMismatchException(
  path: String,
  expected: String,
  actual: String
) : Exception("Checksum mismatch for '$path': expected $expected, got $actual"), RetryableFailure {
  // stored bytes that disagree with the recorded checksum disagree on every attempt
  override val transient = false
}

class ChecksumAwareStorage(private val storage: ArtifactStorage) : ArtifactStorage {
  override val accessStorage = storage.accessStorage

  override suspend fun write(path: String, content: InputStream): ArtifactReference {
    val digest = MessageDigest.getInstance("SHA-256")
    val digestStream = DigestInputStream(content, digest)
    val ref = storage.write(path, digestStream)
    val checksum = digest.digest().toHexString()
    return ref.copy(checksum = checksum)
  }

  override suspend fun read(ref: ArtifactReference): InputStream {
    val expected = ref.checksum
    val content = storage.read(ref)

    if (expected.isEmpty()) {
      return content
    }

    return ChecksumVerifyingInputStream(content, expected, ref.path)
  }

  override suspend fun readAccess(ref: ArtifactReference, duration: Duration) = storage.readAccess(ref, duration)
  override suspend fun writeAccess(path: String, duration: Duration) = storage.writeAccess(path, duration)
}

private class ChecksumVerifyingInputStream(
  source: InputStream,
  private val expectedChecksum: String,
  private val path: String
) : DigestInputStream(source, MessageDigest.getInstance("SHA-256")) {
  override fun close() {
    super.close()
    val actualChecksum = digest.digest().toHexString()
    if (actualChecksum != expectedChecksum) {
      throw ChecksumMismatchException(path, expectedChecksum, actualChecksum)
    }
  }
}
