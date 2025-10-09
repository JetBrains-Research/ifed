package org.jetbrains.ifed.objectStorage.gcp

import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.objectStorage.api.ObjectStorage
import org.jetbrains.ifed.objectStorage.api.proto.ObjectReference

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