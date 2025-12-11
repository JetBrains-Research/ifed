package org.jetbrains.ifed.artifactStorage.factory

import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.artifactStorage.api.ArtifactGroupReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import java.security.MessageDigest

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

  override fun readAccess(ref: ArtifactReference) = storage.readAccess(ref)
  override fun writeAccess(path: String) = storage.writeAccess(path)
  override fun group(prefix: String, refs: List<ArtifactReference>) = storage.group(prefix, refs)
  override fun ungroup(groupRef: ArtifactGroupReference) = storage.ungroup(groupRef)
}
