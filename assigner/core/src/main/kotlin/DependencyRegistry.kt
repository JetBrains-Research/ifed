package org.jetbrains.ifed.assigner.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.slf4j.LoggerFactory

data class DependencyState(
  val os: String,
  val arch: String,
  val gpu: Boolean,
  val libc: String?,
  val requestedVersions: Map<String, String>,
) {
  /** Platform identifier for dependency file paths, e.g. "osx-aarch64" or "linux-x86_64". */
  val platformId: String
    get() {
      val osPrefix = when (os) {
        "macos" -> "osx"
        "linux" -> "linux"
        else -> os.replace(" ", "-")
      }
      val archSuffix = when (arch) {
        "amd64", "x86_64" -> "x86_64"
        "aarch64", "arm64" -> "aarch64"
        else -> arch
      }
      return "$osPrefix-$archSuffix"
    }

  /** Variant for dependency selection: "cuda" when GPU is requested, "cpu" otherwise. */
  val variant: String get() = if (gpu) "cuda" else "cpu"
}

data class DependencyResolution(
  val toInstall: Map<String, ArtifactReference>,
  val storage: ArtifactStorageSpec,
)

interface DependencyRegistry {
  suspend fun resolve(state: DependencyState): DependencyResolution
}

class DependencySourceException(message: String, cause: Throwable? = null) : Exception(message, cause)

data class DependencyConfig(
  val storageSpec: ArtifactStorageSpec,
)

data class PackageLayout(val name: String) {
  private val prefix = "deps/$name"
  fun payload(version: String, platformId: String, variant: String) =
    "$prefix/$version/$platformId-$variant.tar.gz"

  fun checksum(version: String, platformId: String, variant: String) =
    payload(version, platformId, variant) + ".sha256"
}

class DependencyRegistryOverStorage(private val config: DependencyConfig) : DependencyRegistry {
  companion object {
    private val log = LoggerFactory.getLogger(DependencyRegistryOverStorage::class.java)
    private val SAFE_SEGMENT = Regex("^[A-Za-z0-9._-]+$")
    private val DEPENDENCY_NAMES = listOf("pytorch-agent-bridge")
  }

  override suspend fun resolve(state: DependencyState): DependencyResolution {
    val platformId = state.platformId
    val variant = state.variant
    require(SAFE_SEGMENT.matches(platformId)) { "Invalid platform id: '$platformId'" }
    require(SAFE_SEGMENT.matches(variant)) { "Invalid variant: '$variant'" }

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
          fetchFile(storage, pkg.checksum(version, platformId, variant))
        }
      }
      if (checksum == null) {
        log.warn("Missing checksum for dependency '{}' version '{}' ({}-{})", name, version, platformId, variant)
        continue
      }
      result[name] = ArtifactReference(
        path = pkg.payload(version, platformId, variant),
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
