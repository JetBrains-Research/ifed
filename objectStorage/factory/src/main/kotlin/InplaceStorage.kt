package org.jetbrains.ifed.objectStorage.factory

import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.objectStorage.api.ObjectStorage
import org.jetbrains.ifed.objectStorage.api.proto.ObjectReference
import org.jetbrains.ifed.objectStorage.api.proto.objectReference

internal class InplaceStorge : ObjectStorage {
    override suspend fun read(ref: ObjectReference) = ByteString(ref.content.toByteArray())
    override suspend fun write(path: String, content: ByteString) = objectReference {
        this.path = path
        this.content = com.google.protobuf.ByteString.copyFrom(content.toByteArray())
        checksum = content.checksum()
    }
}