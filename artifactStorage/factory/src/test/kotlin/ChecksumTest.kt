package org.jetbrains.ifed.artifactStorage.factory

import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.InputStream
import java.time.Duration

class ChecksumTest {
  @Test
  fun testChecksumAwareStorageWrite() = runTest {
    val mockStorage = MockStorage()
    val checksumStorage = ChecksumAwareStorage(mockStorage)
    val ref = checksumStorage.write("test.txt", "file content".toByteArray().inputStream())
    assertEquals("test.txt", ref.path)
    assertEquals("e0ac3601005dfa1864f5392aabaf7d898b1b5bab854f1acb4491bcd806b76b0c", ref.checksum)
  }

  @Test
  fun testChecksumAwareStorageReadWithoutChecksum() = runTest {
    val mockStorage = MockStorage()
    mockStorage.data["test.txt"] = "file content".toByteArray()
    val checksumStorage = ChecksumAwareStorage(mockStorage)
    val content = checksumStorage.read(ArtifactReference("test.txt", "")).use { it.readBytes().decodeToString() }
    assertEquals("file content", content)
  }

  @Test
  fun testChecksumAwareStorageReadWithValidChecksum() = runTest {
    val mockStorage = MockStorage()
    mockStorage.data["test.txt"] = "file content".toByteArray()
    val checksumStorage = ChecksumAwareStorage(mockStorage)
    val content = checksumStorage.read(
      ArtifactReference(
        "test.txt",
        "e0ac3601005dfa1864f5392aabaf7d898b1b5bab854f1acb4491bcd806b76b0c"
      )
    ).use { it.readBytes().decodeToString() }

    assertEquals("file content", content)
  }

  @Test
  fun testChecksumAwareStorageReadWithInvalidChecksum() = runTest {
    val mockStorage = MockStorage()
    mockStorage.data["test.txt"] = "file content".toByteArray()
    val checksumStorage = ChecksumAwareStorage(mockStorage)
    val exception = assertThrows<ChecksumMismatchException> {
      checksumStorage.read(ArtifactReference("test.txt", "wrong-checksum")).use { it.readBytes() }
    }

    assertEquals(
      "Checksum mismatch for 'test.txt': expected wrong-checksum, got e0ac3601005dfa1864f5392aabaf7d898b1b5bab854f1acb4491bcd806b76b0c",
      exception.message
    )
  }

  @Test
  fun testChecksumMismatchExceptionIsPermanent() {
    assertFalse(ChecksumMismatchException("p", "expected", "actual").transient)
  }

  @Test
  fun testChecksumAwareStorageAccessStorage() {
    val mockStorage = MockStorage()
    val checksumStorage = ChecksumAwareStorage(mockStorage)
    assertEquals(ArtifactStorageSpec.Http("http://mock"), checksumStorage.accessStorage)
  }

  @Test
  fun testChecksumAwareStorageReadAccess() = runTest {
    val mockStorage = MockStorage()
    val checksumStorage = ChecksumAwareStorage(mockStorage)
    val ref = ArtifactReference("test.txt", "checksum")
    val access = checksumStorage.readAccess(ref, Duration.ofMinutes(5))
    assertEquals("http://mock/test.txt", access.path)
    assertEquals("checksum", access.checksum)
  }

  @Test
  fun testChecksumAwareStorageWriteAccess() = runTest {
    val mockStorage = MockStorage()
    val checksumStorage = ChecksumAwareStorage(mockStorage)
    val url = checksumStorage.writeAccess("test.txt", Duration.ofMinutes(5))
    assertEquals("http://mock/test.txt", url)
  }

  private class MockStorage : ArtifactStorage {
    val data = mutableMapOf<String, ByteArray>()
    override val accessStorage = ArtifactStorageSpec.Http("http://mock")

    override suspend fun read(ref: ArtifactReference): InputStream {
      return (data[ref.path] ?: throw RuntimeException("Not found: ${ref.path}")).inputStream()
    }

    override suspend fun write(path: String, content: InputStream): ArtifactReference {
      data[path] = content.readBytes()
      return ArtifactReference(path, "")
    }

    override suspend fun readAccess(ref: ArtifactReference, duration: Duration) = ArtifactReference(
      path = "http://mock/${ref.path}",
      checksum = ref.checksum
    )

    override suspend fun writeAccess(path: String, duration: Duration): String {
      return "http://mock/$path"
    }
  }
}
