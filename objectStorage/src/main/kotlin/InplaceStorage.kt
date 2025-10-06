package org.jetbrains.ifed.objectStorage

import kotlinx.io.bytestring.ByteString
import org.jetbrains.objectStorage.api.ObjectReference
import org.jetbrains.objectStorage.api.objectReference

internal class InplaceStorge : ObjectStorage {
    override suspend fun read(ref: ObjectReference) = ByteString(ref.content.toByteArray())
    override suspend fun write(path: String, content: ByteString) = objectReference {
        this.path = path
        checksum = "" // todo: implement
        this.content = com.google.protobuf.ByteString.copyFrom(content.toByteArray())
    }
}