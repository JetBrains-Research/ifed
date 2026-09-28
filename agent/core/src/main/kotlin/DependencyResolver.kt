package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.ChecksumMismatchException
import org.jetbrains.ifed.artifactStorage.factory.HttpStorageException
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.AssignerAgentApi
import org.jetbrains.ifed.assigner.api.http.DependencyResolveRequest
import org.jetbrains.ifed.common.std.RetryableFailure
import org.jetbrains.ifed.common.std.TarGz
import org.jetbrains.ifed.common.std.deleteRecursivelyNoFollow
import org.jetbrains.ifed.common.std.isTransientFailure
import org.jetbrains.ifed.common.types.SystemCapabilities
import org.slf4j.LoggerFactory
import java.nio.channels.FileLock
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText

enum class DependencyFailureReason(val description: String) {
  MISSING_ARTIFACT("The requested dependency is not available from the server."),
  INVALID_MANIFEST("The dependency manifest is invalid."),
  DOWNLOAD_FAILED("The dependency could not be downloaded."),
  CHECKSUM_FAILED("The dependency checksum did not match."),
  INVALID_PACKAGE("The dependency package is incomplete or invalid."),
  INSTALL_FAILED("The dependency could not be installed."),
}

class DependencyResolutionException(
  val reason: DependencyFailureReason,
  override val transient: Boolean,
  cause: Throwable? = null,
) : Exception("${reason.name}: ${reason.description}", cause), RetryableFailure

data class DependencyInstallation(val dependencyDir: Path, val libraryDir: Path)

class DependencyResolver(
  cacheDir: Path,
  private val assigner: AssignerAgentApi,
  private val system: SystemCapabilities,
  private val allowGpu: Boolean = false,
  private val resourceClassLoader: ClassLoader = DependencyResolver::class.java.classLoader,
  private val localBridgeDir: Path? = null,
  private val storageFactory: (ArtifactStorageSpec) -> ArtifactStorage = ::createArtifactStorage,
) : AutoCloseable {
  companion object {
    private val log = LoggerFactory.getLogger(DependencyResolver::class.java)
    private val SAFE_NAME = Regex("^[A-Za-z0-9][A-Za-z0-9._-]*$")
    private val SHA256 = Regex("^[a-f0-9]{64}$")
    private val VERSION_RESOURCES = mapOf("pytorch-agent-bridge" to "bridge-version.txt")
    private val LIB_NAME_PATTERN = Regex(".*\\.(so|dylib|dll)(\\.[0-9]+)*$")
    private const val BRIDGE_LIB_PREFIX = "libpytorch_agent_bridge-"
    // The JVM mutex prevents overlapping file locks within this process.
    private val cacheMutexes = Array(64) { Mutex() }
  }

  private val root = cacheDir.resolve("dependencies-v2").createDirectories().toRealPath()
  val packageDir: Path = root.resolve("packages").createDirectories()
  private val viewsDir = root.resolve("views").createDirectories()
  private val view = viewsDir.resolve(UUID.randomUUID().toString())
  val dependencyDir: Path = view.resolve("deps")
  val libraryDir: Path = view.resolve("lib")
  private val mutex = Mutex()
  private var installed: DependencyInstallation? = null
  private var closed = false

  suspend fun resolveAll(): DependencyInstallation = mutex.withLock {
    check(!closed) { "Dependency resolver is closed" }
    installed?.let { return@withLock it }
    val packages = if (localBridgeDir != null) {
      mapOf("pytorch-agent-bridge" to validateLocalBridge(localBridgeDir))
    } else {
      val request = DependencyResolveRequest(
        os = system.os ?: error("OS not detected"),
        arch = system.arch ?: error("Architecture not detected"),
        gpu = allowGpu,
        libc = system.libc,
        requestedVersions = detectRequestedVersions(),
      )
      // Refresh signed download access on every bootstrap attempt.
      val manifest = assigner.resolveDependencies(request)
      if (!manifest.artifacts.keys.containsAll(request.requestedVersions.keys)) {
        throw DependencyResolutionException(DependencyFailureReason.MISSING_ARTIFACT, transient = true)
      }
      if (manifest.artifacts.any { (name, ref) -> !SAFE_NAME.matches(name) || !SHA256.matches(ref.checksum) }) {
        throw DependencyResolutionException(DependencyFailureReason.INVALID_MANIFEST, transient = false)
      }
      try {
        withCacheLock {
          cleanupStaging()
          manifest.artifacts.toSortedMap().mapValues { (name, ref) -> install(name, ref, manifest.storage) }
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: DependencyResolutionException) {
        throw e
      } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        throw DependencyResolutionException(DependencyFailureReason.INSTALL_FAILED, transient = false, e)
      }
    }
    try {
      withCacheLock {
        cleanupStaging()
        publishView(packages)
        DependencyInstallation(dependencyDir, libraryDir).also { installed = it }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: DependencyResolutionException) {
      throw e
    } catch (e: Exception) {
      currentCoroutineContext().ensureActive()
      throw DependencyResolutionException(DependencyFailureReason.INSTALL_FAILED, transient = false, e)
    }
  }

  private suspend fun <T> withCacheLock(block: suspend () -> T): T = withContext(Dispatchers.IO) {
    val mutex = cacheMutexes[(root.hashCode() and Int.MAX_VALUE) % cacheMutexes.size]
    mutex.withLock {
      FileChannel.open(root.resolve("install.lock"), CREATE, WRITE).use { channel ->
        acquireLock(channel).use { block() }
      }
    }
  }

  private suspend fun acquireLock(channel: FileChannel): FileLock {
    while (true) {
      currentCoroutineContext().ensureActive()
      val lock = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
      if (lock != null) return lock
      delay(50)
    }
  }

  private fun cleanupStaging() {
    val parents = Files.list(packageDir).use { paths -> paths.filter { Files.isDirectory(it, NOFOLLOW_LINKS) }.toList() } + listOf(viewsDir)
    for (parent in parents) {
      Files.list(parent).use { paths ->
        paths.filter { it.fileName.toString().startsWith(".staging-") }.forEach(::deleteRecursivelyNoFollow)
      }
    }
  }

  private suspend fun install(name: String, ref: ArtifactReference, storage: ArtifactStorageSpec): Path {
    val parent = packageDir.resolve(name).createDirectories()
    val target = parent.resolve(ref.checksum)
    if (Files.exists(target, NOFOLLOW_LINKS)) {
      validatePackage(name, target)
      if (target.resolve(".checksum").readText().trim() != ref.checksum) {
        throw DependencyResolutionException(DependencyFailureReason.INVALID_PACKAGE, transient = false)
      }
      return target
    }
    val stage = Files.createTempDirectory(parent, ".staging-")
    return staged(stage) {
      val tarball = stage.resolve("archive.tar.gz")
      try {
        storageFactory(storage).use { it.download(ref, tarball) }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        val reason = if (e is ChecksumMismatchException) DependencyFailureReason.CHECKSUM_FAILED
          else DependencyFailureReason.DOWNLOAD_FAILED
        val retry = isTransientFailure(e) || e is NoSuchElementException || (e is HttpStorageException && e.statusCode in listOf(401, 403))
        throw DependencyResolutionException(reason, retry, e)
      }
      currentCoroutineContext().ensureActive()
      val contents = stage.resolve("contents").createDirectories()
      try {
        TarGz.extract(tarball, contents)
        validatePackage(name, contents)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        throw DependencyResolutionException(DependencyFailureReason.INVALID_PACKAGE, transient = false, e)
      }
      contents.resolve(".checksum").writeText(ref.checksum)
      currentCoroutineContext().ensureActive()
      Files.move(contents, target, ATOMIC_MOVE)
      log.info("Installed dependency: {}", name)
      target
    }
  }

  private fun validatePackage(name: String, dir: Path) {
    require(Files.isDirectory(dir, NOFOLLOW_LINKS)) { "Dependency is not a directory" }
    val files = Files.walk(dir).use { paths -> paths.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.toList() }
    require(files.isNotEmpty()) { "Empty dependency package" }
    if (name == "pytorch-agent-bridge") {
      val os = if (system.os == "macos") "osx" else system.os
      val arch = when (system.arch) { "amd64", "x86_64" -> "x86_64"; "arm64", "aarch64" -> "aarch64"; else -> system.arch }
      val ext = if (system.os == "macos") "dylib" else "so"
      for (lib in listOf("$BRIDGE_LIB_PREFIX$os-$arch.$ext", "libtorch.$ext", "libtorch_cpu.$ext", "libc10.$ext")) {
        require(Files.isRegularFile(dir.resolve(lib), NOFOLLOW_LINKS) && Files.size(dir.resolve(lib)) > 0) {
          "Dependency is missing a required native library"
        }
      }
    }
  }

  private suspend fun validateLocalBridge(dir: Path): Path = withContext(Dispatchers.IO) {
    require(Files.isDirectory(dir)) { "IFED_BRIDGE_PATH is not a directory: $dir" }
    val src = dir.toRealPath()
    require(libraries(src).any { it.fileName.toString().startsWith(BRIDGE_LIB_PREFIX) }) {
      "IFED_BRIDGE_PATH holds no $BRIDGE_LIB_PREFIX* library"
    }
    src
  }

  private fun libraries(dir: Path): List<Path> = Files.walk(dir).use { paths ->
    paths.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) && it.fileName.toString().matches(LIB_NAME_PATTERN) }.sorted().toList()
  }

  private suspend fun publishView(packages: Map<String, Path>) {
    val stage = Files.createTempDirectory(viewsDir, ".staging-")
    staged(stage) {
      val deps = stage.resolve("deps").createDirectories()
      val libs = stage.resolve("lib").createDirectories()
      for ((name, path) in packages) {
        Files.createSymbolicLink(deps.resolve(name), path)
        for (lib in libraries(path)) {
          val link = libs.resolve(lib.fileName)
          require(!Files.exists(link, NOFOLLOW_LINKS)) { "Dependency library names collide" }
          Files.createSymbolicLink(link, lib)
        }
      }
      currentCoroutineContext().ensureActive()
      Files.move(stage, view, ATOMIC_MOVE)
    }
  }

  private suspend fun <T> staged(stage: Path, block: suspend () -> T): T {
    var failure: Throwable? = null
    try {
      return block()
    } catch (e: Throwable) {
      failure = e
      throw e
    } finally {
      try { deleteRecursivelyNoFollow(stage) } catch (cleanup: Exception) {
        if (failure != null) failure.addSuppressed(cleanup) else throw cleanup
      }
    }
  }

  private fun detectRequestedVersions(): Map<String, String> = buildMap {
    for ((name, resource) in VERSION_RESOURCES) {
      val version = resourceClassLoader.getResourceAsStream(resource)
        ?.bufferedReader()?.use { it.readText().trim() }?.ifBlank { null }
      if (version != null) put(name, version)
    }
  }

  override fun close() = runBlocking {
    mutex.withLock {
      closed = true
      withContext(Dispatchers.IO) { deleteRecursivelyNoFollow(view) }
    }
  }
}
