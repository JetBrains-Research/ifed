import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.decodeToString
import kotlinx.io.bytestring.encodeToByteString
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.pubsub.gcp.server.StorageEmulator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.nio.file.Path

@Testcontainers
class TestGcsStorage {
    val rootDir: Path = Path.of(requireNotNull(System.getProperty("projectDir")))

    @Container
    val gcs = StorageEmulator("test-project", rootDir)

    @Test
    fun testReadWrite() = runTest {
        gcs.buckerFactory.create("test-bucket")
        val spec = ArtifactStorageSpec.Gcs(
            projectId = "test-project",
            emulatorEndpoint = gcs.endpoint,
            bucketName = "test-bucket",
            prefix = "test/prefix",
        )

        val store = createArtifactStorage(spec)
        val ref = store.write("some-path/test.txt", "file content".encodeToByteString())
        assertEquals(ref.path, "some-path/test.txt")
        assertEquals(ref.checksum, "e0ac3601005dfa1864f5392aabaf7d898b1b5bab854f1acb4491bcd806b76b0c")

        val content = store.read(ref)
        assertEquals("file content", content.decodeToString())
    }
}