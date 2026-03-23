package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.AssignerApi
import org.jetbrains.ifed.assigner.api.http.DependencyResolveRequest
import org.jetbrains.ifed.common.std.Platform
import org.jetbrains.ifed.common.std.TarGz
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

class AssignerDependencyResolver(
  cacheDir: Path,
  private val assigner: AssignerApi,
) {
  companion object {
    private val log = LoggerFactory.getLogger(AssignerDependencyResolver::class.java)
    private val SAFE_NAME = Regex("^[A-Za-z0-9._-]+$")
    private val VERSION_RESOURCES = mapOf(
      "pytorch-agent-bridge" to "/bridge-version.txt",
    )
  }

  private val depsDir = cacheDir.resolve("deps")

  private data class ResolvedManifest(
    val storageSpec: ArtifactStorageSpec,
    val artifacts: Map<String, ArtifactReference>,
  )

  private val manifestMutex = Mutex()

  @Volatile
  private var cachedManifest: ResolvedManifest? = null

  suspend fun resolve(name: String): Path? {
    val manifest = getManifest()
    val cached = cachedPath(name)
    val ref = manifest.artifacts[name] ?: return cached
    val localChecksum = readChecksum(name)
    if (localChecksum == ref.checksum && cached != null) {
      return cached
    }

    return download(name, ref, manifest.storageSpec)
  }

  private suspend fun getManifest(): ResolvedManifest {
    cachedManifest?.let { return it }

    return manifestMutex.withLock {
      cachedManifest?.let { return it }

      val platform = Platform.native
        ?: error("Unsupported platform: ${Platform.os}-${Platform.arch}")

      depsDir.createDirectories()
      val request = DependencyResolveRequest(
        platform = platform,
        capabilities = detectCapabilities(),
        requestedVersions = detectRequestedVersions(),
      )

      val response = assigner.resolveDependencies(request)
      log.debug("Assigner returned {} dependencies to update", response.artifacts.size)
      val result = ResolvedManifest(response.storage, response.artifacts)
      cachedManifest = result
      result
    }
  }

  private suspend fun download(name: String, ref: ArtifactReference, storageSpec: ArtifactStorageSpec): Path? {
    require(SAFE_NAME.matches(name)) { "Invalid dependency name: '$name'" }

    return withContext(Dispatchers.IO) {
      val artifactDir = depsDir.resolve(name)
      val tarball = depsDir.resolve("$name.download.tar.gz")
      try {
        log.info("Downloading dependency: $name (${ref.path})")
        createArtifactStorage(storageSpec).use { storage ->
          storage.download(ref, tarball)
        }
        // Clean the old version before extracting the new one
        if (artifactDir.exists()) {
          artifactDir.toFile().deleteRecursively()
        }
        artifactDir.createDirectories()
        TarGz.extract(tarball, artifactDir)
        writeChecksum(name, ref.checksum)
        log.info("Installed dependency: $name")
        artifactDir
      } catch (e: Exception) {
        log.error("Failed to download dependency $name: ${e.message}", e)
        null
      } finally {
        Files.deleteIfExists(tarball)
      }
    }
  }

  private fun cachedPath(name: String): Path? {
    val dir = depsDir.resolve(name)
    return if (dir.resolve(".checksum").exists()) dir else null
  }

  private fun readChecksum(name: String): String? {
    val file = depsDir.resolve(name).resolve(".checksum")
    return if (file.exists()) file.readText().trim() else null
  }

  private fun writeChecksum(name: String, checksum: String) {
    depsDir.resolve(name).resolve(".checksum").writeText(checksum)
  }

  private fun detectRequestedVersions(): Map<String, String> = buildMap {
    for ((name, resource) in VERSION_RESOURCES) {
      val version = javaClass.getResourceAsStream(resource)
        ?.bufferedReader()?.readText()?.trim()?.ifBlank { null }
      if (version != null) put(name, version)
    }
  }

  private fun detectCapabilities(): List<String> {
    // TODO: GPU detection (Stage 7)
    return listOf("cpu")
  }
}
