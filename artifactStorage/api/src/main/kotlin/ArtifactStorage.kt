package org.jetbrains.ifed.artifactStorage.api

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.io.bytestring.ByteString

data class ArtifactItem(val ref: ArtifactReference, val content: ByteString)

interface ArtifactStorage {
  suspend fun read(ref: ArtifactReference): ByteString
  suspend fun write(path: String, content: ByteString): ArtifactReference

  fun readAccess(ref: ArtifactReference): ArtifactReadAccess
  fun writeAccess(ref: ArtifactReference): ArtifactWriteAccess

  suspend fun read(groupRef: ArtifactGroupReference): ReceiveChannel<ArtifactItem> {
    val ch = Channel<ArtifactItem>(Channel.BUFFERED)
    groupRef.refs.forEach { ref ->
      val content = read(ref)
      ch.send(ArtifactItem(ref, content))
    }

    ch.close()
    return ch
  }

  suspend fun write(groupRef: ArtifactGroupReference, items: ReceiveChannel<ArtifactItem>) = ArtifactGroupReference(
    dir = groupRef.dir,
    refs = buildList {
      items.consumeEach { item ->
        add(write(item.ref.path, item.content))
      }
    }
  )
}
