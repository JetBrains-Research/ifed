package org.jetbrains.ifed.tool

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.assigner.core.DependencyConfig
import org.jetbrains.ifed.assigner.core.DependencyRegistry
import org.jetbrains.ifed.assigner.core.DependencyRegistryOverStorage
import org.jetbrains.ifed.assigner.core.DependencyResolution
import org.jetbrains.ifed.assigner.core.DependencySourceException
import org.jetbrains.ifed.assigner.core.DependencyState
import org.jetbrains.ifed.assigner.core.PackageLayout
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.io.path.deleteIfExists

class NativeBridgeReleaseRegistry(
  private val directory: Path,
  private val downloadAsset: (String, String, Path) -> Unit = ::downloadNativeBridgeAsset,
) : DependencyRegistry {
  private val delegate = DependencyRegistryOverStorage(DependencyConfig(ArtifactStorageSpec.Fs(directory)))
  private val mutex = Mutex()

  override suspend fun resolve(state: DependencyState): DependencyResolution {
    val version = state.requestedVersions["pytorch-agent-bridge"] ?: return delegate.resolve(state)
    require(Regex("[0-9a-f]{8}").matches(version)) { "Invalid native bridge version: $version" }
    require(state.variant == "cpu") { "GitHub native bridge releases currently support CPU only; set IFED_DEPS_BASE_DIR for ${state.variant}" }
    require(state.platformId in setOf("linux-x86_64", "osx-aarch64")) {
      "No GitHub native bridge release for ${state.platformId}; set IFED_DEPS_BASE_DIR"
    }
    try {
      mutex.withLock { withContext(Dispatchers.IO) { ensureBridge(version, state.platformId) } }
    } catch (error: Exception) {
      throw DependencySourceException(
        "Native bridge $version for ${state.platformId} is unavailable. Check GitHub access and release assets.", error)
    }
    return delegate.resolve(state)
  }

  private fun ensureBridge(version: String, platform: String) {
    val layout = PackageLayout("pytorch-agent-bridge")
    val archive = directory.resolve(layout.payload(version, platform, "cpu"))
    val checksum = directory.resolve(layout.checksum(version, platform, "cpu"))
    if (Files.isRegularFile(archive) && Files.isRegularFile(checksum)) {
      verify(archive, checksum)
      return
    }

    Files.createDirectories(archive.parent)
    val temporary = Files.createTempDirectory(archive.parent, ".download-")
    try {
      val name = "$platform-cpu.tar.gz"
      val stagedArchive = temporary.resolve(name)
      val stagedChecksum = temporary.resolve("$name.sha256")
      val tag = "native-bridge-v$version"
      downloadAsset(tag, name, stagedArchive)
      downloadAsset(tag, "$name.sha256", stagedChecksum)
      verify(stagedArchive, stagedChecksum)
      Files.move(stagedArchive, archive, StandardCopyOption.REPLACE_EXISTING)
      Files.move(stagedChecksum, checksum, StandardCopyOption.REPLACE_EXISTING)
    } finally {
      Files.list(temporary).use { files -> files.forEach { it.deleteIfExists() } }
      temporary.deleteIfExists()
    }
  }

  private fun verify(archive: Path, checksum: Path) {
    val expected = Files.readString(checksum).trim()
    require(Regex("[0-9a-f]{64}").matches(expected)) { "Invalid native bridge checksum" }
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(archive).use { input ->
      val buffer = ByteArray(8192)
      while (true) {
        val size = input.read(buffer)
        if (size < 0) break
        digest.update(buffer, 0, size)
      }
    }
    val actual = digest.digest().joinToString("") { "%02x".format(it) }
    require(actual == expected) { "SHA-256 mismatch for native bridge ${archive.fileName}" }
  }
}

private fun downloadNativeBridgeAsset(tag: String, assetName: String, destination: Path) {
  val url = "${ToolReleases.downloadBase}/$tag/$assetName"
  val connection = URL(url).openConnection() as HttpURLConnection
  connection.connectTimeout = 15_000
  connection.readTimeout = 300_000
  try {
    when (connection.responseCode) {
      HttpURLConnection.HTTP_OK -> connection.inputStream.use { input ->
        Files.newOutputStream(destination).use { output -> input.copyTo(output) }
      }
      HttpURLConnection.HTTP_NOT_FOUND, HttpURLConnection.HTTP_FORBIDDEN ->
        GitHubReleaseAccess.downloadReleaseAsset(tag, assetName, destination)
      else -> error("Native bridge download failed: HTTP ${connection.responseCode} from $url")
    }
  } finally {
    connection.disconnect()
  }
}
