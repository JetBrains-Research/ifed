package org.jetbrains.ifed.artifactStorage.factory

import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.ByteString
import kotlinx.io.bytestring.decodeToString
import kotlinx.io.bytestring.encodeToByteString
import org.jetbrains.ifed.artifactStorage.api.ArtifactAccessType
import org.jetbrains.ifed.artifactStorage.api.ArtifactReadAccess
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration

class ChecksumTest {
  @Test
  fun testChecksumExtension() {
    val content = "file content".encodeToByteString()
    val checksum = content.checksum()
    assertEquals("e0ac3601005dfa1864f5392aabaf7d898b1b5bab854f1acb4491bcd806b76b0c", checksum)
  }

  @Test
  fun testChecksumEmptyContent() {
    val content = "".encodeToByteString()
    val checksum = content.checksum()
    // SHA-256 of empty string
    assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", checksum)
  }

  @Test
  fun testChecksumAwareStorageWrite() = runTest {
    val mockStorage = MockStorage()
    val checksumStorage = ChecksumAwareStorage(mockStorage)

    val ref = checksumStorage.write("test.txt", "file content".encodeToByteString())

    assertEquals("test.txt", ref.path)
    assertEquals("e0ac3601005dfa1864f5392aabaf7d898b1b5bab854f1acb4491bcd806b76b0c", ref.checksum)
  }

  @Test
  fun testChecksumAwareStorageReadWithoutChecksum() = runTest {
    val mockStorage = MockStorage()
    mockStorage.data["test.txt"] = "file content".encodeToByteString()
    val checksumStorage = ChecksumAwareStorage(mockStorage)

    val content = checksumStorage.read(ArtifactReference("test.txt", ""))

    assertEquals("file content", content.decodeToString())
  }

  @Test
  fun testChecksumAwareStorageReadWithValidChecksum() = runTest {
    val mockStorage = MockStorage()
    mockStorage.data["test.txt"] = "file content".encodeToByteString()
    val checksumStorage = ChecksumAwareStorage(mockStorage)

    val content = checksumStorage.read(
      ArtifactReference(
        "test.txt",
        "e0ac3601005dfa1864f5392aabaf7d898b1b5bab854f1acb4491bcd806b76b0c"
      )
    )

    assertEquals("file content", content.decodeToString())
  }

  @Test
  fun testChecksumAwareStorageReadWithInvalidChecksum() = runTest {
    val mockStorage = MockStorage()
    mockStorage.data["test.txt"] = "file content".encodeToByteString()
    val checksumStorage = ChecksumAwareStorage(mockStorage)

    val exception = assertThrows<ChecksumMismatchException> {
      checksumStorage.read(ArtifactReference("test.txt", "wrong-checksum"))
    }

    assertEquals(
      "Checksum mismatch for 'test.txt': expected wrong-checksum, got e0ac3601005dfa1864f5392aabaf7d898b1b5bab854f1acb4491bcd806b76b0c",
      exception.message
    )
  }

  @Test
  fun testChecksumAwareStorageAccessStorage() {
    val mockStorage = MockStorage()
    val checksumStorage = ChecksumAwareStorage(mockStorage)

    assertEquals(ArtifactStorageSpec.Http, checksumStorage.accessStorage)
  }

  @Test
  fun testChecksumAwareStorageReadAccess() {
    val mockStorage = MockStorage()
    val checksumStorage = ChecksumAwareStorage(mockStorage)

    val ref = ArtifactReference("test.txt", "checksum")
    val access = checksumStorage.readAccess(ref)

    assertEquals("test.txt", access.uri)
  }

  @Test
  fun testChecksumAwareStorageWriteAccess() = runTest {
    val mockStorage = MockStorage()
    val checksumStorage = ChecksumAwareStorage(mockStorage)

    val url = checksumStorage.writeAccess("test.txt", Duration.ofMinutes(5))

    assertEquals("http://mock/test.txt", url)
  }

  private class MockStorage : ArtifactStorage {
    val data = mutableMapOf<String, ByteString>()

    override val accessStorage = ArtifactStorageSpec.Http

    override suspend fun read(ref: ArtifactReference): ByteString {
      return data[ref.path] ?: throw RuntimeException("Not found: ${ref.path}")
    }

    override suspend fun write(path: String, content: ByteString): ArtifactReference {
      data[path] = content
      return ArtifactReference(path, "")
    }

    override fun readAccess(ref: ArtifactReference): ArtifactReadAccess {
      return ArtifactReadAccess(ref.path, ArtifactAccessType.URL, ref.checksum)
    }

    override suspend fun writeAccess(path: String, duration: Duration): String {
      return "http://mock/$path"
    }
  }
}
