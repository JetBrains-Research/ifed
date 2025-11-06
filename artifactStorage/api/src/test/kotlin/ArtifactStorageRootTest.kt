import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageRoot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.nio.file.Path

class ArtifactStorageRootTest {
    @Test
    fun testGcsUri() {
        val root = ArtifactStorageRoot.Gcs(
            projectId = "test-project",
            emulatorEndpoint = "http://localhost:9090",
            bucketName = "test-bucket",
            prefix = "my/prefix",
        )

        val ref = ArtifactReference("test/path")
        assertEquals("http://localhost:9090/test-bucket/my/prefix/test/path", root.uri(ref))
    }

    @Test
    fun testAbsPath() {
        val root = ArtifactStorageRoot.File(rootDir = Path.of("/tmp/storage"))
        val ref = ArtifactReference("test/path")
        assertEquals(Path.of("/tmp/storage/test/path"), root.absPath(ref))
    }
}