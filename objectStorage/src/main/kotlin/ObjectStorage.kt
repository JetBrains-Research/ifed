package org.jetbrains.ifed.objectStorage

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.io.bytestring.ByteString
import org.jetbrains.objectStorage.api.ObjectGroupReference
import org.jetbrains.objectStorage.api.ObjectReference
import org.jetbrains.objectStorage.api.objectGroupReference

data class ObjectItem(val ref: ObjectReference, val content: ByteString)

interface ObjectStorage {
    suspend fun read(ref: ObjectReference): ByteString
    suspend fun write(path: String, content: ByteString): ObjectReference

    suspend fun read(groupRef: ObjectGroupReference): ReceiveChannel<ObjectItem> {
        val ch = Channel<ObjectItem>(Channel.BUFFERED)
        groupRef.refList.forEach { ref ->
            val content = read(ref)
            ch.send(ObjectItem(ref, content))
        }

        ch.close()
        return ch
    }

    suspend fun write(groupRef: ObjectGroupReference, items: ReceiveChannel<ObjectItem>) = objectGroupReference {
        prefix = groupRef.prefix
        items.consumeEach { item ->
            ref += write(item.ref.path, item.content)
        }
    }
}