package org.jetbrains.ifed.artifactStorage.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.common.std.NoArg
import java.nio.file.Path
import kotlin.io.path.div

@NoArg
data class ArtifactGroupReference(
  val dir: String,
  val refs: List<ArtifactReference>,
) {
  companion object {
    fun group(prefix: String, refs: List<ArtifactReference>) = ArtifactGroupReference(
      dir = prefix,
      refs = refs.map { it.copy(path = it.path.removePrefix(prefix).removePrefix("/")) }
    )
  }

  data class ArtifactGroupItem(val ref: ArtifactReference, val content: ByteString)

  suspend fun read(storage: ArtifactStorage): ReceiveChannel<ArtifactGroupItem> {
    val ch = Channel<ArtifactGroupItem>(Channel.BUFFERED)
    ungroup().forEach { ref -> ch.send(ArtifactGroupItem(ref, storage.read(ref))) }
    ch.close()
    return ch
  }

  suspend fun download(storage: ArtifactStorage, targetDir: Path): List<Path> {
    withContext(Dispatchers.IO) {
      targetDir.toFile().mkdirs()
    }

    return coroutineScope {
      ungroup().mapIndexed { index, ref ->
        async(Dispatchers.IO) {
          val targetPath = targetDir.resolve("agent_state_$index.bin")
          storage.download(ref, targetPath)
          targetPath
        }
      }.awaitAll()
    }
  }

  fun ungroup() = this.refs.map {
    it.copy(path = (Path.of(this.dir) / it.path).toString())
  }.toList()
}
