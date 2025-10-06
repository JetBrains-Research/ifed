package org.jetbrains.ifed.objectStorage

import kotlinx.io.bytestring.ByteString
import org.jetbrains.objectStorage.api.ObjectReference

class GcpStorage(
    private val bucketName: String,
    private val prefix: String
) : ObjectStorage {
    override suspend fun read(ref: ObjectReference): ByteString {
        TODO("Not yet implemented")
    }

    override suspend fun write(path: String, content: ByteString): ObjectReference {
        TODO("Not yet implemented")
    }
}