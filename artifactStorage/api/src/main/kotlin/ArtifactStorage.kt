package org.jetbrains.ifed.artifactStorage.api

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.io.bytestring.ByteString

data class ArtifactItem(val ref: ArtifactReference, val content: ByteString)

interface ArtifactStorage {
  // todo: replace ByteString with InputStream/OutputStream
  suspend fun read(ref: ArtifactReference): ByteString
  suspend fun write(path: String, content: ByteString): ArtifactReference

  fun readAccess(ref: ArtifactReference): ArtifactReadAccess
  fun writeAccess(path: String): ArtifactWriteAccess

  fun group(prefix: String, refs: List<ArtifactReference>): ArtifactGroupReference
  fun ungroup(groupRef: ArtifactGroupReference): List<ArtifactReference>

  suspend fun read(groupRef: ArtifactGroupReference): ReceiveChannel<ArtifactItem> {
    val ch = Channel<ArtifactItem>(Channel.BUFFERED)
    ungroup(groupRef).forEach { ref -> ch.send(ArtifactItem(ref, read(ref))) }
    ch.close()
    return ch
  }
}
