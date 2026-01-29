import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.decodeToString
import kotlinx.io.bytestring.encodeToByteString
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import kotlin.io.path.writeText

class FileStorageTest {
  @Test
  fun testReadWithoutChecksum() = runTest {
    val tmpDir = Files.createTempDirectory("test-storage")
    try {
      val rootDir = tmpDir.toFile().toPath()
      val spec = ArtifactStorageSpec.Fs(rootDir = rootDir)
      val store = createArtifactStorage(spec)
      Files.createDirectories(rootDir.resolve("some-path"))
      val tmpFile = tmpDir.resolve("some-path/test.txt")
      tmpFile.writeText("file content")
      val content = store.read(ArtifactReference("some-path/test.txt", ""))
      assertEquals("file content", content.decodeToString())
    } finally {
      tmpDir.toFile().deleteRecursively()
    }
  }

  @Test
  fun testReadWithChecksum() = runTest {
    val tmpDir = Files.createTempDirectory("test-storage")
    try {
      val rootDir = tmpDir.toFile().toPath()
      val spec = ArtifactStorageSpec.Fs(rootDir = rootDir)
      val store = createArtifactStorage(spec)
      Files.createDirectories(rootDir.resolve("some-path"))
      val tmpFile = tmpDir.resolve("some-path/test.txt")
      tmpFile.writeText("file content")
      val content = store.read(
        ArtifactReference(
          "some-path/test.txt",
          checksum = "e0ac3601005dfa1864f5392aabaf7d898b1b5bab854f1acb4491bcd806b76b0c"
        )
      )
      assertEquals("file content", content.decodeToString())
    } finally {
      tmpDir.toFile().deleteRecursively()
    }
  }

  @Test
  fun testReadWithWrongChecksum() = runTest {
    val tmpDir = Files.createTempDirectory("test-storage")
    try {
      val rootDir = tmpDir.toFile().toPath()
      val spec = ArtifactStorageSpec.Fs(rootDir = rootDir)
      val store = createArtifactStorage(spec)
      Files.createDirectories(rootDir.resolve("some-path"))
      val tmpFile = tmpDir.resolve("some-path/test.txt")
      tmpFile.writeText("file content")
      assertThrows<Exception> {
        store.read(
          ArtifactReference(
            "some-path/test.txt",
            checksum = "wrong-checksum"
          )
        )
      }
    } finally {
      tmpDir.toFile().deleteRecursively()
    }
  }

  @Test
  fun testWrite() = runTest {
    val tmpDir = Files.createTempDirectory("test-storage")
    val rootDir = tmpDir.toFile().toPath()
    val spec = ArtifactStorageSpec.Fs(rootDir = rootDir)
    val store = createArtifactStorage(spec)
    Files.createDirectories(rootDir.resolve("some-path"))
    val ref = store.write("some-path/test.txt", "file content".encodeToByteString())
    val tmpFile = tmpDir.resolve("some-path/test.txt")
    assertEquals("file content", tmpFile.toFile().readText())
    assertEquals(ref.path, "some-path/test.txt")
    assertEquals(ref.checksum, "e0ac3601005dfa1864f5392aabaf7d898b1b5bab854f1acb4491bcd806b76b0c")
  }

  @Test
  fun testReadPathTraversalBlocked() = runTest {
    val tmpDir = Files.createTempDirectory("test-storage")
    try {
      val rootDir = tmpDir.toFile().toPath()
      val spec = ArtifactStorageSpec.Fs(rootDir = rootDir)
      val store = createArtifactStorage(spec)
      assertThrows<RuntimeException> {
        store.read(ArtifactReference("../../../etc/passwd", ""))
      }
    } finally {
      tmpDir.toFile().deleteRecursively()
    }
  }

  @Test
  fun testWritePathTraversalBlocked() = runTest {
    val tmpDir = Files.createTempDirectory("test-storage")
    try {
      val rootDir = tmpDir.toFile().toPath()
      val spec = ArtifactStorageSpec.Fs(rootDir = rootDir)
      val store = createArtifactStorage(spec)
      assertThrows<RuntimeException> {
        store.write("../../../tmp/malicious.txt", "malicious content".encodeToByteString())
      }
    } finally {
      tmpDir.toFile().deleteRecursively()
    }
  }

  @Test
  fun testPathTraversalWithEmbeddedDotDot() = runTest {
    val tmpDir = Files.createTempDirectory("test-storage")
    try {
      val rootDir = tmpDir.toFile().toPath()
      val spec = ArtifactStorageSpec.Fs(rootDir = rootDir)
      val store = createArtifactStorage(spec)
      assertThrows<RuntimeException> {
        store.read(ArtifactReference("some-path/../../etc/passwd", ""))
      }
    } finally {
      tmpDir.toFile().deleteRecursively()
    }
  }
}
