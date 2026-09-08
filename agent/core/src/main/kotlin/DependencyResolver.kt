package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.AssignerAgentApi
import org.jetbrains.ifed.assigner.api.http.DependencyResolveRequest
import org.jetbrains.ifed.common.std.TarGz
import org.jetbrains.ifed.common.std.deleteRecursivelyNoFollow
import org.jetbrains.ifed.common.types.SystemCapabilities
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

class DependencyResolver(
  cacheDir: Path,
  private val assigner: AssignerAgentApi,
  private val system: SystemCapabilities,
  private val allowGpu: Boolean = false,
  private val resourceClassLoader: ClassLoader = DependencyResolver::class.java.classLoader,
  private val localBridgeDir: Path? = null,
) {
  companion object {
    private val log = LoggerFactory.getLogger(DependencyResolver::class.java)
    private val SAFE_NAME = Regex("^[A-Za-z0-9._-]+$")
    private val VERSION_RESOURCES = mapOf("pytorch-agent-bridge" to "bridge-version.txt")
    private val LIB_NAME_PATTERN = Regex(".*\\.(so|dylib|dll)(\\.[0-9]+)*$")
    private const val BRIDGE_LIB_PREFIX = "libpytorch_agent_bridge-"
  }

  val dependencyDir: Path = cacheDir.resolve("deps").also { it.createDirectories() }
  val libraryDir: Path = cacheDir.resolve("lib").also { it.createDirectories() }

  private data class ResolvedManifest(
    val storageSpec: ArtifactStorageSpec,
    val artifacts: Map<String, ArtifactReference>,
  )

  private val manifestMutex = Mutex()

  @Volatile
  private var cachedManifest: ResolvedManifest? = null

  suspend fun resolveAll() {
    if (localBridgeDir != null) {
      installLocalBridge(localBridgeDir)
      return
    }
    val manifest = getManifest()
    for (name in manifest.artifacts.keys) {
      resolve(name)
    }
    linkLibraries()
  }

  // Local dev (IFED_BRIDGE_PATH): use an already-built bridge dir in place — symlink it as the
  // resolved dependency and link its shared libs into libraryDir. No download, copy, or repack.
  private fun installLocalBridge(dir: Path) {
    require(Files.isDirectory(dir)) { "IFED_BRIDGE_PATH is not a directory: $dir" }
    val src = dir.toAbsolutePath()
    val libs = Files.list(src).use { paths ->
      paths.filter { it.fileName.toString().matches(LIB_NAME_PATTERN) }.toList()
    }
    // A wrong or emptied dir would otherwise link nothing, leaving the engine unavailable and
    // the agent unassignable - a FEDERATE stall that reports nothing anywhere.
    require(libs.any { it.fileName.toString().startsWith(BRIDGE_LIB_PREFIX) }) {
      "IFED_BRIDGE_PATH=$dir holds no $BRIDGE_LIB_PREFIX* library"
    }
    val bridge = dependencyDir.resolve("pytorch-agent-bridge")
    if (Files.exists(bridge, LinkOption.NOFOLLOW_LINKS)) deleteRecursivelyNoFollow(bridge)
    Files.createSymbolicLink(bridge, src)
    libraryDir.toFile().listFiles()?.forEach { it.delete() }
    for (lib in libs) {
      Files.createSymbolicLink(libraryDir.resolve(lib.fileName.toString()), lib.toAbsolutePath())
    }
    log.info("Using local pytorch-agent-bridge from {} (IFED_BRIDGE_PATH)", src)
  }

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
      dependencyDir.createDirectories()
      val request = DependencyResolveRequest(
        os = system.os ?: error("OS not detected"),
        arch = system.arch ?: error("Architecture not detected"),
        gpu = allowGpu,
        libc = system.libc,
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
      val artifactDir = dependencyDir.resolve(name)
      val tarball = dependencyDir.resolve("$name.download.tar.gz")
      try {
        log.info("Downloading dependency: $name (${ref.path})")
        createArtifactStorage(storageSpec).use { storage ->
          storage.download(ref, tarball)
        }
        if (artifactDir.exists()) {
          deleteRecursivelyNoFollow(artifactDir)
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
    val dir = dependencyDir.resolve(name)
    return if (dir.resolve(".checksum").exists()) dir else null
  }

  private fun readChecksum(name: String): String? {
    val file = dependencyDir.resolve(name).resolve(".checksum")
    return if (file.exists()) file.readText().trim() else null
  }

  private fun writeChecksum(name: String, checksum: String) {
    dependencyDir.resolve(name).resolve(".checksum").writeText(checksum)
  }

  private fun linkLibraries() {
    libraryDir.toFile().listFiles()?.forEach { it.delete() }
    dependencyDir.toFile().listFiles()?.filter { it.isDirectory }?.forEach { depDir ->
      depDir.walkTopDown().onEnter { !Files.isSymbolicLink(it.toPath()) }
        .filter { it.isFile && !Files.isSymbolicLink(it.toPath()) && it.name.matches(LIB_NAME_PATTERN) }
        .forEach { libFile ->
          val link = libraryDir.resolve(libFile.name)
          if (!link.toFile().exists()) {
            Files.createSymbolicLink(link, libFile.toPath())
            log.debug("Linked library: {} -> {}", link, libFile)
          }
        }
    }
  }

  private fun detectRequestedVersions(): Map<String, String> = buildMap {
    for ((name, resource) in VERSION_RESOURCES) {
      val version = resourceClassLoader.getResourceAsStream(resource)
        ?.bufferedReader()?.readText()?.trim()?.ifBlank { null }
      if (version != null) {
        log.debug("Detected dependency version: {}={}", name, version)
        put(name, version)
      }
    }
  }
}
