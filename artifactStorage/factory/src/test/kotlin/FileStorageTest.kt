import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.FsStorageException
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.io.InputStream
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import kotlin.io.path.writeText

class FileStorageTest {
  @Test
  fun `cancelled upload stays cancellation across file storage`(@TempDir dir: Path) = runTest {
    val store = createArtifactStorage(ArtifactStorageSpec.Fs(dir))
    val failure = assertThrows<CancellationException> {
      store.write("partial", object : InputStream() {
        override fun read(): Int = throw CancellationException("cancelled")
      })
    }
    assertEquals("cancelled", failure.message)
  }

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
      val content = store.read(ArtifactReference("some-path/test.txt", "")).use { it.readBytes().decodeToString() }
      assertEquals("file content", content)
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
      ).use { it.readBytes().decodeToString() }
      assertEquals("file content", content)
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
        ).use { it.readBytes() }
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
    val ref = store.write("some-path/test.txt", "file content".toByteArray().inputStream())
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
        store.write("../../../tmp/malicious.txt", "malicious content".toByteArray().inputStream())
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

  @Test
  fun testReadMissingArtifactThrowsNoSuchElement() = runTest {
    val tmpDir = Files.createTempDirectory("test-storage")
    try {
      val rootDir = tmpDir.toFile().toPath()
      val spec = ArtifactStorageSpec.Fs(rootDir = rootDir)
      val store = createArtifactStorage(spec)
      assertThrows<NoSuchElementException> {
        store.read(ArtifactReference("missing.txt", ""))
      }
    } finally {
      tmpDir.toFile().deleteRecursively()
    }
  }

  // A directory will never become a readable file, so it must be a permanent verdict, not retried.
  @Test
  fun testReadOfDirectoryThrowsNoSuchElement() = runTest {
    val tmpDir = Files.createTempDirectory("test-storage")
    try {
      val rootDir = tmpDir.toFile().toPath()
      val spec = ArtifactStorageSpec.Fs(rootDir = rootDir)
      val store = createArtifactStorage(spec)
      Files.createDirectories(rootDir.resolve("some-dir"))
      assertThrows<NoSuchElementException> {
        store.read(ArtifactReference("some-dir", ""))
      }
    } finally {
      tmpDir.toFile().deleteRecursively()
    }
  }

  @Test
  fun testReadPathTraversalThrowsIllegalArgument() = runTest {
    val tmpDir = Files.createTempDirectory("test-storage")
    try {
      val rootDir = tmpDir.toFile().toPath()
      val spec = ArtifactStorageSpec.Fs(rootDir = rootDir)
      val store = createArtifactStorage(spec)
      assertThrows<IllegalArgumentException> {
        store.read(ArtifactReference("../../../etc/passwd", ""))
      }
    } finally {
      tmpDir.toFile().deleteRecursively()
    }
  }

  @Test
  fun testFsStorageExceptionIsTransient() {
    assertTrue(FsStorageException("x", null).transient)
  }
}
