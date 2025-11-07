import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.nio.file.Path

class ArtifactStorageRootTest {
    @Test
    fun testGcsUri() {
        val root = ArtifactStorageType.Gcs(
            projectId = "test-project",
            emulatorEndpoint = "http://localhost:9090",
            bucketName = "test-bucket",
            prefix = "my/prefix",
        )

        val ref = ArtifactReference("test/path")
        assertEquals("http://localhost:9090/test-bucket/my/prefix/test/path", root.resolve(ref))
    }

    @Test
    fun testGcsHostPrefixEmulator() {
        val root = ArtifactStorageType.Gcs(
            projectId = "test-project",
            emulatorEndpoint = "http://localhost:9090",
            bucketName = "test-bucket",
            prefix = "my/prefix",
        )

        assertEquals("http://localhost:9090/test-bucket/my/prefix", root.hostPrefix())
    }

    @Test
    fun testGcsHostPrefixEmulatorNoPrefix() {
        val root = ArtifactStorageType.Gcs(
            projectId = "test-project",
            emulatorEndpoint = "http://localhost:9090",
            bucketName = "test-bucket",
        )

        assertEquals("http://localhost:9090/test-bucket", root.hostPrefix())
    }

    @Test
    fun testGcsHostPrefix() {
        val root = ArtifactStorageType.Gcs(
            projectId = "test-project",
            bucketName = "test-bucket",
            prefix = "my/prefix",
        )

        assertEquals("https://storage.googleapis.com/test-bucket/my/prefix", root.hostPrefix())
    }

    @Test
    fun testAbsPath() {
        val root = ArtifactStorageType.File(rootDir = Path.of("/tmp/storage"))
        val ref = ArtifactReference("test/path")
        assertEquals(Path.of("/tmp/storage/test/path"), root.resolve(ref))
    }
}