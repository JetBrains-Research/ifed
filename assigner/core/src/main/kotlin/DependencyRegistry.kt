package org.jetbrains.ifed.assigner.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.common.std.NativePlatform
import org.slf4j.LoggerFactory

data class DependencyState(
  val platform: NativePlatform,
  val capabilities: List<String>,
  val requestedVersions: Map<String, String>,
)

data class DependencyResolution(
  val toInstall: Map<String, ArtifactReference>,
  val storage: ArtifactStorageSpec,
)

interface DependencyRegistry {
  suspend fun resolve(state: DependencyState): DependencyResolution
}

data class DependencyConfig(
  val storageSpec: ArtifactStorageSpec,
)

data class PackageLayout(val name: String) {
  private val prefix = "deps/$name"
  fun payload(version: String, platform: NativePlatform, variant: String) =
    "$prefix/$version/${platform.id}-$variant.tar.gz"

  fun checksum(version: String, platform: NativePlatform, variant: String) =
    payload(version, platform, variant) + ".sha256"
}

class DependencyRegistryOverStorage(private val config: DependencyConfig) : DependencyRegistry {
  companion object {
    private val log = LoggerFactory.getLogger(DependencyRegistryOverStorage::class.java)
    private val SAFE_SEGMENT = Regex("^[A-Za-z0-9._-]+$")
    private val DEPENDENCY_NAMES = listOf("pytorch-agent-bridge")
  }

  override suspend fun resolve(state: DependencyState): DependencyResolution {
    val variant = state.capabilities.firstOrNull { SAFE_SEGMENT.matches(it) }
    if (variant == null) {
      log.warn("No valid variant in capabilities: {}", state.capabilities)
      return DependencyResolution(toInstall = emptyMap(), storage = config.storageSpec)
    }

    val result = mutableMapOf<String, ArtifactReference>()
    for (name in DEPENDENCY_NAMES) {
      val version = state.requestedVersions[name] ?: continue
      if (!SAFE_SEGMENT.matches(version)) {
        log.warn("Invalid version string for '{}': '{}'", name, version)
        continue
      }
      val pkg = PackageLayout(name)
      val checksum = withContext(Dispatchers.IO) {
        createArtifactStorage(config.storageSpec).use { storage ->
          fetchFile(storage, pkg.checksum(version, state.platform, variant))
        }
      }
      if (checksum == null) {
        log.warn("Missing checksum for dependency '{}' version '{}' ({}-{})", name, version, state.platform.id, variant)
        continue
      }
      result[name] = ArtifactReference(
        path = pkg.payload(version, state.platform, variant),
        checksum = checksum,
      )
    }

    return DependencyResolution(toInstall = result, storage = config.storageSpec)
  }

  private suspend fun fetchFile(storage: ArtifactStorage, path: String): String? {
    val ref = ArtifactReference(path = path, checksum = "")
    return try {
      storage.read(ref).use { it.bufferedReader().readText().trim() }
    } catch (e: Exception) {
      log.warn("Failed to fetch file '{}': {}", path, e.message)
      null
    }
  }
}
