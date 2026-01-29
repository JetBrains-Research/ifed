package org.jetbrains.ifed.artifactStorage.factory

import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import java.security.MessageDigest
import java.time.Duration

fun ByteString.checksum(): String = MessageDigest.getInstance("SHA-256").let {
  it.update(this.toByteArray())
  it.digest().toHexString()
}

class ChecksumMismatchException(
  path: String,
  expected: String,
  actual: String
) : Exception("Checksum mismatch for '$path': expected $expected, got $actual")

class ChecksumAwareStorage(private val storage: ArtifactStorage) : ArtifactStorage {
  override val accessStorage = storage.accessStorage
  override suspend fun write(path: String, content: ByteString): ArtifactReference {
    return storage.write(path, content).copy(
      checksum = content.checksum()
    )
  }

  override suspend fun read(ref: ArtifactReference): ByteString {
    val expected = ref.checksum
    val content = storage.read(ref)
    if (expected.isEmpty()) {
      return content
    }

    val actual = content.checksum()
    if (actual != expected) {
      throw ChecksumMismatchException(ref.path, expected, actual)
    }

    return content
  }

  override suspend fun readAccess(ref: ArtifactReference, duration: Duration) = storage.readAccess(ref, duration)
  override suspend fun writeAccess(path: String, duration: Duration) = storage.writeAccess(path, duration)
}
