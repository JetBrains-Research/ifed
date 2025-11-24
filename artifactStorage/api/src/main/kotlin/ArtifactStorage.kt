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
  fun writeAccess(path: String): ArtifactWriteAccess

  fun absolute(base: String, relative: ArtifactReference): ArtifactReference
  fun relative(base: String, ref: ArtifactReference): ArtifactReference

  suspend fun read(groupRef: ArtifactGroupReference): ReceiveChannel<ArtifactItem> {
    val ch = Channel<ArtifactItem>(Channel.BUFFERED)
    groupRef.refs.forEach { ref ->
      val absRef = absolute(groupRef.dir, ref)
      val content = read(absRef)
      ch.send(ArtifactItem(absRef, content))
    }

    ch.close()
    return ch
  }

  suspend fun write(groupRef: ArtifactGroupReference, items: ReceiveChannel<ArtifactItem>) = ArtifactGroupReference(
    dir = groupRef.dir,
    refs = buildList {
      items.consumeEach { item ->
        val absRef = absolute(groupRef.dir, item.ref)
        add(relative(groupRef.dir, write(absRef.path, item.content)))
      }
    }
  )
}
