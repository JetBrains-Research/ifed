package org.jetbrains.ifed.objectStorage.factory

import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.objectStorage.api.ObjectStorage
import org.jetbrains.ifed.objectStorage.api.proto.ObjectReference
import org.jetbrains.ifed.objectStorage.api.proto.copy
import java.security.MessageDigest

private fun ByteString.checksum(): String = MessageDigest.getInstance("SHA-256").let {
    it.update(this.toByteArray())
    it.digest().toHexString()
}

class ChecksumMismatchException(
    val path: String,
    expected: String,
    actual: String
) : Exception("Checksum mismatch for '$path': expected $expected, got $actual")

class ChecksumAwareStorage(private val storage: ObjectStorage) : ObjectStorage by storage {
    override suspend fun write(path: String, content: ByteString): ObjectReference {
        return storage.write(path, content).copy {
            checksum = content.checksum()
        }
    }

    override suspend fun read(ref: ObjectReference): ByteString {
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
}