package org.jetbrains.ifed.artifactStorage.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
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

  suspend fun download(storage: ArtifactStorage, targetDir: Path, maxBytes: Long? = null): List<Path> {
    withContext(Dispatchers.IO) {
      targetDir.toFile().mkdirs()
    }

    return coroutineScope {
      ungroup().mapIndexed { index, ref ->
        async(Dispatchers.IO) {
          val targetPath = targetDir.resolve("agent_state_$index.bin")
          storage.download(ref, targetPath, maxBytes = maxBytes)
          targetPath
        }
      }.awaitAll()
    }
  }

  fun ungroup() = this.refs.map {
    it.copy(path = (Path.of(this.dir) / it.path).toString())
  }.toList()
}
