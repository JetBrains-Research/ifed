package org.jetbrains.ifed.artifactStorage.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.common.std.NoArg
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.div

@NoArg
data class ArtifactGroupReference(
  val dir: String,
  val refs: List<ArtifactReference>,
) {
  companion object {
    const val DEFAULT_DOWNLOAD_CONCURRENCY = 8

    fun group(prefix: String, refs: List<ArtifactReference>) = ArtifactGroupReference(
      dir = prefix,
      refs = refs.map { it.copy(path = it.path.removePrefix(prefix).removePrefix("/")) }
    )
  }

  suspend fun download(
    storage: ArtifactStorage,
    targetDir: Path,
    maxBytes: Long? = null,
  ): List<Path> = download(storage, targetDir, maxBytes, DEFAULT_DOWNLOAD_CONCURRENCY)

  suspend fun download(
    storage: ArtifactStorage,
    targetDir: Path,
    maxBytes: Long? = null,
    maxConcurrency: Int,
  ): List<Path> {
    require(maxConcurrency > 0) { "maxConcurrency must be positive" }
    withContext(Dispatchers.IO) {
      targetDir.toFile().mkdirs()
    }

    val artifacts = ungroup()
    val paths = artifacts.indices.map { targetDir.resolve("agent_state_$it.bin") }
    val nextIndex = AtomicInteger()
    coroutineScope {
      List(minOf(artifacts.size, maxConcurrency)) {
        async(Dispatchers.IO) {
          while (true) {
            ensureActive()
            val index = nextIndex.getAndIncrement()
            if (index >= artifacts.size) break
            storage.download(artifacts[index], paths[index], maxBytes = maxBytes)
          }
        }
      }.awaitAll()
    }
    return paths
  }

  fun ungroup() = this.refs.map {
    it.copy(path = (Path.of(this.dir) / it.path).toString())
  }.toList()
}
