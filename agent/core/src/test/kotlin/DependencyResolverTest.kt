package org.jetbrains.ifed.agent.core

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.common.std.TarGz
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.AssignerAgentApi
import org.jetbrains.ifed.assigner.api.http.DependencyResolveRequest
import org.jetbrains.ifed.assigner.api.http.DependencyResolveResponse
import org.jetbrains.ifed.common.types.SystemCapabilities
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DependencyResolverTest {

  private fun createTarGz(dest: Path, entryName: String, content: String) {
    TarGz.create(dest, mapOf(entryName to content.toByteArray()))
  }

  private suspend fun uploadTarball(localTarball: Path, spec: ArtifactStorageSpec, path: String): ArtifactReference {
    return createArtifactStorage(spec).use { storage ->
      Files.newInputStream(localTarball).use { input -> storage.write(path, input) }
    }
  }

  @Test
  fun `resolve downloads and extracts artifact on first call`(@TempDir tmpDir: Path) = runTest {
    val storageRoot = tmpDir.resolve("storage").also { Files.createDirectories(it) }
    val storageSpec = ArtifactStorageSpec.Fs(rootDir = storageRoot)
    val localTar = tmpDir.resolve("mylib.tar.gz")
    createTarGz(localTar, "mylib.so", "native library content")
    val ref = uploadTarball(localTar, storageSpec, "deps/mylib.tar.gz")

    val assigner = mockk<AssignerAgentApi>(relaxed = true)
    coEvery { assigner.resolveDependencies(any()) } returns DependencyResolveResponse(
      storage = storageSpec, artifacts = mapOf("mylib" to ref),
    )

    val resolver = DependencyResolver(tmpDir.resolve("cache"), assigner, SystemCapabilities(os = "linux", arch = "x86_64"))
    val path = resolver.resolve("mylib")

    assertNotNull(path)
    assertTrue(path.resolve("mylib.so").exists())
    assertEquals("native library content", path.resolve("mylib.so").readText())
  }

  @Test
  fun `resolve writes checksum after download`(@TempDir tmpDir: Path) = runTest {
    val storageRoot = tmpDir.resolve("storage").also { Files.createDirectories(it) }
    val storageSpec = ArtifactStorageSpec.Fs(rootDir = storageRoot)
    val localTar = tmpDir.resolve("mylib.tar.gz")
    createTarGz(localTar, "lib.so", "content")
    val ref = uploadTarball(localTar, storageSpec, "deps/mylib.tar.gz")

    val assigner = mockk<AssignerAgentApi>(relaxed = true)
    coEvery { assigner.resolveDependencies(any()) } returns DependencyResolveResponse(
      storage = storageSpec, artifacts = mapOf("mylib" to ref),
    )

    val cacheDir = tmpDir.resolve("cache")
    val resolver = DependencyResolver(cacheDir, assigner, SystemCapabilities(os = "linux", arch = "x86_64"))
    resolver.resolve("mylib")

    val checksumFile = cacheDir.resolve("deps/mylib/.checksum")
    assertTrue(checksumFile.exists())
    assertEquals(ref.checksum, checksumFile.readText().trim())
  }

  @Test
  fun `resolve returns cached path when checksum matches`(@TempDir tmpDir: Path) = runTest {
    val storageRoot = tmpDir.resolve("storage").also { Files.createDirectories(it) }
    val storageSpec = ArtifactStorageSpec.Fs(rootDir = storageRoot)
    val cacheDir = tmpDir.resolve("cache")
    val depDir = cacheDir.resolve("deps/mylib").also { Files.createDirectories(it) }
    depDir.resolve(".checksum").toFile().writeText("matching-checksum")
    depDir.resolve("lib.so").toFile().writeText("cached")

    val assigner = mockk<AssignerAgentApi>(relaxed = true)
    coEvery { assigner.resolveDependencies(any()) } returns DependencyResolveResponse(
      storage = storageSpec, artifacts = emptyMap(),
    )

    val resolver = DependencyResolver(cacheDir, assigner, SystemCapabilities(os = "linux", arch = "x86_64"))
    val path = resolver.resolve("mylib")

    // Returns cached path, artifact not in response but cached locally
    assertNotNull(path)
    assertEquals(depDir, path)
  }

  @Test
  fun `resolve returns null for unknown artifact`(@TempDir tmpDir: Path) = runTest {
    val storageSpec = ArtifactStorageSpec.Fs(rootDir = tmpDir.resolve("storage").also { Files.createDirectories(it) })
    val assigner = mockk<AssignerAgentApi>(relaxed = true)
    coEvery { assigner.resolveDependencies(any()) } returns DependencyResolveResponse(
      storage = storageSpec, artifacts = emptyMap(),
    )

    val resolver = DependencyResolver(tmpDir.resolve("cache"), assigner, SystemCapabilities(os = "linux", arch = "x86_64"))
    val path = resolver.resolve("nonexistent")

    assertNull(path)
  }

  @Test
  fun `resolve queries assigner only once for multiple calls`(@TempDir tmpDir: Path) = runTest {
    val storageRoot = tmpDir.resolve("storage").also { Files.createDirectories(it) }
    val storageSpec = ArtifactStorageSpec.Fs(rootDir = storageRoot)

    val tarA = tmpDir.resolve("libA.tar.gz")
    val tarB = tmpDir.resolve("libB.tar.gz")
    createTarGz(tarA, "a.so", "A")
    createTarGz(tarB, "b.so", "B")
    val refA = uploadTarball(tarA, storageSpec, "deps/libA.tar.gz")
    val refB = uploadTarball(tarB, storageSpec, "deps/libB.tar.gz")

    val assigner = mockk<AssignerAgentApi>(relaxed = true)
    coEvery { assigner.resolveDependencies(any()) } returns DependencyResolveResponse(
      storage = storageSpec, artifacts = mapOf("libA" to refA, "libB" to refB),
    )

    val resolver = DependencyResolver(tmpDir.resolve("cache"), assigner, SystemCapabilities(os = "linux", arch = "x86_64"))

    // First call triggers the assigner query
    val pathA = resolver.resolve("libA")
    // Second call reuses cached manifest, downloads only libB
    val pathB = resolver.resolve("libB")

    assertNotNull(pathA)
    assertNotNull(pathB)
    assertTrue(pathA.resolve("a.so").exists())
    assertTrue(pathB.resolve("b.so").exists())

    // Assigner was called exactly once
    coVerify(exactly = 1) { assigner.resolveDependencies(any()) }
  }

  @Test
  fun `resolve sends capabilities and requestedVersions`(@TempDir tmpDir: Path) = runTest {
    val storageSpec = ArtifactStorageSpec.Fs(rootDir = tmpDir.resolve("storage").also { Files.createDirectories(it) })
    val cacheDir = tmpDir.resolve("cache")

    val assigner = mockk<AssignerAgentApi>(relaxed = true)
    var captured: DependencyResolveRequest? = null
    coEvery { assigner.resolveDependencies(any()) } coAnswers {
      captured = firstArg()
      DependencyResolveResponse(storage = storageSpec, artifacts = emptyMap())
    }

    val resolver = DependencyResolver(cacheDir, assigner, SystemCapabilities(os = "linux", arch = "x86_64"))
    resolver.resolve("anything")

    assertNotNull(captured)
    assertNotNull(captured!!.os)
    assertNotNull(captured!!.arch)
    assertNotNull(captured!!.requestedVersions)
  }

  @Test
  fun `resolve throws when assigner fails`(@TempDir tmpDir: Path) = runTest {
    val assigner = mockk<AssignerAgentApi>(relaxed = true)
    coEvery { assigner.resolveDependencies(any()) } throws RuntimeException("unreachable")

    val resolver = DependencyResolver(tmpDir.resolve("cache"), assigner, SystemCapabilities(os = "linux", arch = "x86_64"))
    assertFailsWith<RuntimeException> { resolver.resolve("mylib") }
  }

  @Test
  fun `resolve cleans up tarball after extraction`(@TempDir tmpDir: Path) = runTest {
    val storageRoot = tmpDir.resolve("storage").also { Files.createDirectories(it) }
    val storageSpec = ArtifactStorageSpec.Fs(rootDir = storageRoot)
    val localTar = tmpDir.resolve("mylib.tar.gz")
    createTarGz(localTar, "lib.so", "content")
    val ref = uploadTarball(localTar, storageSpec, "deps/mylib.tar.gz")

    val assigner = mockk<AssignerAgentApi>(relaxed = true)
    coEvery { assigner.resolveDependencies(any()) } returns DependencyResolveResponse(
      storage = storageSpec, artifacts = mapOf("mylib" to ref),
    )

    val cacheDir = tmpDir.resolve("cache")
    val resolver = DependencyResolver(cacheDir, assigner, SystemCapabilities(os = "linux", arch = "x86_64"))
    resolver.resolve("mylib")

    assertFalse(cacheDir.resolve("deps/mylib/download.tar.gz").exists())
  }

  @Test
  fun `resolve extracts nested directory structure`(@TempDir tmpDir: Path) = runTest {
    val storageRoot = tmpDir.resolve("storage").also { Files.createDirectories(it) }
    val storageSpec = ArtifactStorageSpec.Fs(rootDir = storageRoot)
    val localTar = tmpDir.resolve("mylib.tar.gz")
    TarGz.create(localTar, mapOf("include/mylib.h" to "header".toByteArray()))
    val ref = uploadTarball(localTar, storageSpec, "deps/mylib.tar.gz")

    val assigner = mockk<AssignerAgentApi>(relaxed = true)
    coEvery { assigner.resolveDependencies(any()) } returns DependencyResolveResponse(
      storage = storageSpec, artifacts = mapOf("mylib" to ref),
    )

    val cacheDir = tmpDir.resolve("cache")
    val resolver = DependencyResolver(cacheDir, assigner, SystemCapabilities(os = "linux", arch = "x86_64"))
    resolver.resolve("mylib")

    assertTrue(cacheDir.resolve("deps/mylib/include/mylib.h").exists())
    assertEquals("header", cacheDir.resolve("deps/mylib/include/mylib.h").readText())
  }

  private fun bridgeDir(root: Path, vararg names: String): Path =
    root.resolve("native-libs").also { dir ->
      Files.createDirectories(dir)
      for (name in names) Files.writeString(dir.resolve(name), "native")
    }

  @Test
  fun `resolveAll links a local bridge dir and its libraries`(@TempDir tmpDir: Path) = runTest {
    val bridge = bridgeDir(tmpDir, "libpytorch_agent_bridge-osx-aarch64.dylib", "libtorch.dylib", "notes.txt")
    val assigner = mockk<AssignerAgentApi>()
    val resolver = DependencyResolver(
      tmpDir.resolve("cache"), assigner, SystemCapabilities(os = "linux", arch = "x86_64"),
      localBridgeDir = bridge,
    )

    resolver.resolveAll()

    val link = resolver.dependencyDir.resolve("pytorch-agent-bridge")
    assertTrue(Files.isSymbolicLink(link))
    assertEquals(bridge.toAbsolutePath(), Files.readSymbolicLink(link))
    assertTrue(resolver.libraryDir.resolve("libpytorch_agent_bridge-osx-aarch64.dylib").exists())
    assertTrue(resolver.libraryDir.resolve("libtorch.dylib").exists())
    assertFalse(resolver.libraryDir.resolve("notes.txt").exists())
    // The local branch must never reach the assigner.
    coVerify(exactly = 0) { assigner.resolveDependencies(any()) }
  }

  @Test
  fun `resolveAll rejects a local bridge dir without the bridge library`(@TempDir tmpDir: Path) = runTest {
    val bridge = bridgeDir(tmpDir, "libtorch.dylib")
    val resolver = DependencyResolver(
      tmpDir.resolve("cache"), mockk<AssignerAgentApi>(), SystemCapabilities(os = "linux", arch = "x86_64"),
      localBridgeDir = bridge,
    )

    val error = assertFailsWith<IllegalArgumentException> { resolver.resolveAll() }

    assertTrue(error.message!!.contains("libpytorch_agent_bridge"), error.message)
    assertFalse(resolver.dependencyDir.resolve("pytorch-agent-bridge").exists())
    assertFalse(resolver.libraryDir.resolve("libtorch.dylib").exists())
  }

  @Test
  fun `resolveAll rejects a local bridge dir holding only the ctypes play lib`(@TempDir tmpDir: Path) = runTest {
    val bridge = bridgeDir(tmpDir, "libpytorch_agent_bridge_play-osx-aarch64.dylib", "libtorch.dylib")
    val resolver = DependencyResolver(
      tmpDir.resolve("cache"), mockk<AssignerAgentApi>(), SystemCapabilities(os = "linux", arch = "x86_64"),
      localBridgeDir = bridge,
    )

    assertFailsWith<IllegalArgumentException> { resolver.resolveAll() }

    assertFalse(resolver.dependencyDir.resolve("pytorch-agent-bridge").exists())
  }

  @Test
  fun `resolveAll rejects an empty local bridge dir`(@TempDir tmpDir: Path) = runTest {
    val resolver = DependencyResolver(
      tmpDir.resolve("cache"), mockk<AssignerAgentApi>(), SystemCapabilities(os = "linux", arch = "x86_64"),
      localBridgeDir = bridgeDir(tmpDir),
    )

    assertFailsWith<IllegalArgumentException> { resolver.resolveAll() }
  }

  @Test
  fun `resolveAll rejects a local bridge path that is not a directory`(@TempDir tmpDir: Path) = runTest {
    val file = tmpDir.resolve("bridge-file").also { Files.writeString(it, "not a dir") }
    val resolver = DependencyResolver(
      tmpDir.resolve("cache"), mockk<AssignerAgentApi>(), SystemCapabilities(os = "linux", arch = "x86_64"),
      localBridgeDir = file,
    )

    val error = assertFailsWith<IllegalArgumentException> { resolver.resolveAll() }

    assertTrue(error.message!!.contains("not a directory"), error.message)
  }
}
