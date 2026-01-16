package org.jetbrains.ifed.artifactStorage.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.withContext
import kotlinx.io.bytestring.ByteString
import java.nio.file.Path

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

  suspend fun download(source: ArtifactReference, target: Path): Path {
    val content = read(source)
    val targetFile = target.toFile()
    if (targetFile.exists()) {
      targetFile.delete()
    }

    withContext(Dispatchers.IO) {
      targetFile.parentFile.mkdirs()
      targetFile.createNewFile()
    }

    targetFile.writeBytes(content.toByteArray())
    return targetFile.toPath()
  }

  suspend fun download(groupRef: ArtifactGroupReference, targetDir: Path): List<Path> {
    val paths = mutableListOf<Path>()
    withContext(Dispatchers.IO) {
      targetDir.toFile().mkdirs()
    }

    var index = 0
    for (ref in ungroup(groupRef)) {
      val targetPath = targetDir.resolve("agent_state_$index.bin")
      download(ref, targetPath)
      paths.add(targetPath)
      index++
    }

    return paths
  }

  suspend fun upload(source: Path, target: String): ArtifactReference {
    val srcFile = source.toFile()
    val content = if (srcFile.exists()) srcFile.readBytes() else ByteArray(0)
    return write(target, ByteString(content))
  }
}
