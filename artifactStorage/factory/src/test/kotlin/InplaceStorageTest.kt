import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.decodeToString
import kotlinx.io.bytestring.encodeToByteString
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageRoot
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class InplaceStorageTest {
    @Test
    fun testRead() = runTest {
        val store = createArtifactStorage(ArtifactStorageRoot.InPlace)
        val content = store.read(ArtifactReference.inplaceText("hello"))
        assertEquals("hello", content.decodeToString())
    }

    @Test
    fun testWrite() = runTest {
        val store = createArtifactStorage(ArtifactStorageRoot.InPlace)
        val ref = store.write(path = "/usr/bin/", "bye".encodeToByteString())
        assert(ref.inplaceContent != null)
        assertEquals("bye", ref.inplaceContent!!)
    }
}