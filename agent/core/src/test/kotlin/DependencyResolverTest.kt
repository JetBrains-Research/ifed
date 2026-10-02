package org.jetbrains.ifed.agent.core

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.HttpStorageException
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.http.AssignerAgentApi
import org.jetbrains.ifed.assigner.api.http.DependencyResolveResponse
import org.jetbrains.ifed.common.std.TarGz
import org.jetbrains.ifed.common.types.SystemCapabilities
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DependencyResolverTest {
  @TempDir lateinit var temp: Path
  private val system = SystemCapabilities(os = "linux", arch = "x86_64")
  private val noResources = object : ClassLoader(null) {}
  private val assigner = mockk<AssignerAgentApi>()
  private val storage get() = ArtifactStorageSpec.Fs(temp.resolve("storage").createDirectories())
  private val cache get() = temp.resolve("cache")

  private fun resolver(
    resources: ClassLoader = noResources,
    local: Path? = null,
    factory: (ArtifactStorageSpec) -> ArtifactStorage = ::createArtifactStorage,
    platform: SystemCapabilities = system,
  ) = DependencyResolver(cache, assigner, platform, resourceClassLoader = resources, localBridgeDir = local, storageFactory = factory)

  private fun manifest(vararg artifacts: Pair<String, ArtifactReference>) {
    coEvery { assigner.resolveDependencies(any()) } returns DependencyResolveResponse(storage, mapOf(*artifacts))
  }

  private suspend fun archive(name: String = "a", entries: Map<String, ByteArray> = mapOf("lib.so" to name.toByteArray())): ArtifactReference {
    val tar = temp.resolve("$name.tar.gz")
    TarGz.create(tar, entries)
    return createArtifactStorage(storage).use { it.upload(tar, "$name.tar.gz") }
  }

  private fun resources(version: String = "requested-version") = object : ClassLoader(null) {
    override fun getResourceAsStream(name: String) = if (name == "bridge-version.txt") version.byteInputStream() else null
  }

  private fun assertNoStages() {
    Files.walk(cache).use { paths -> assertTrue(paths.noneMatch { it.fileName.toString().startsWith(".staging-") }) }
  }

  @Test
  fun `verified installation is reused and its view is removed on close`() = runTest {
    val ref = archive()
    manifest("mylib" to ref)
    val first = resolver()
    val installation = first.resolveAll()
    val packagePath = installation.dependencyDir.resolve("mylib").toRealPath()
    assertEquals(ref.checksum, packagePath.fileName.toString())
    assertEquals("a", installation.libraryDir.resolve("lib.so").readText())
    assertEquals(ref.checksum, packagePath.resolve(".checksum").readText())
    assertEquals(installation, first.resolveAll())
    Files.delete(storage.rootDir.resolve(ref.path))
    resolver().use { second ->
      val another = second.resolveAll()
      assertEquals(packagePath, another.dependencyDir.resolve("mylib").toRealPath())
      assertTrue(another.libraryDir != installation.libraryDir)
      first.close()
      assertEquals("a", another.libraryDir.resolve("lib.so").readText())
    }
    assertFalse(installation.dependencyDir.exists())
    assertTrue(packagePath.exists())
    coVerify(exactly = 2) { assigner.resolveDependencies(any()) }
    assertNoStages()
  }

  @Test
  fun `download outage retries with a fresh manifest and never accepts stale cache`() = runTest {
    cache.resolve("deps/mylib").createDirectories().resolve(".checksum").writeText("old")
    val good = archive()
    val missing = good.copy(path = "temporarily-missing.tar.gz")
    coEvery { assigner.resolveDependencies(any()) } returnsMany listOf(
      DependencyResolveResponse(storage, mapOf("mylib" to missing)),
      DependencyResolveResponse(storage, mapOf("mylib" to good)),
    )
    resolver().use { resolver ->
      val failure = assertFailsWith<DependencyResolutionException> { resolver.resolveAll() }
      assertEquals(DependencyFailureReason.DOWNLOAD_FAILED, failure.reason)
      assertTrue(failure.transient)
      assertFalse(resolver.dependencyDir.exists())
      assertNoStages()
      assertEquals("a", resolver.resolveAll().libraryDir.resolve("lib.so").readText())
    }
    coVerify(exactly = 2) { assigner.resolveDependencies(any()) }
    assertTrue(cache.resolve("deps/mylib/.checksum").exists())
  }

  @Test
  fun `missing requested dependency stays pending and request includes the bundled version`() = runTest {
    manifest()
    resolver(resources()).use { resolver ->
      val failure = assertFailsWith<DependencyResolutionException> { resolver.resolveAll() }
      assertEquals(DependencyFailureReason.MISSING_ARTIFACT, failure.reason)
      assertTrue(failure.transient)
      assertFalse(resolver.dependencyDir.exists())
    }
    coVerify { assigner.resolveDependencies(match { it.requestedVersions == mapOf("pytorch-agent-bridge" to "requested-version") && it.os == "linux" && it.arch == "x86_64" }) }
  }

  @Test
  fun `failed replacement preserves the previous installation and running view`() = runTest {
    val good = archive()
    manifest("mylib" to good)
    resolver().use { first ->
      val old = first.resolveAll()
      val bad = createArtifactStorage(storage).use { it.write("corrupt.tar.gz", "not an archive".byteInputStream()) }
      manifest("mylib" to bad)
      resolver().use { second ->
        val error = assertFailsWith<DependencyResolutionException> { second.resolveAll() }
        assertEquals(DependencyFailureReason.INVALID_PACKAGE, error.reason)
        assertFalse(error.transient)
        assertFalse(second.dependencyDir.exists())
        assertEquals("a", old.libraryDir.resolve("lib.so").readText())
      }
      val replacement = archive("new")
      manifest("mylib" to replacement)
      resolver().use { second ->
        assertEquals("new", second.resolveAll().libraryDir.resolve("lib.so").readText())
        assertEquals("a", old.libraryDir.resolve("lib.so").readText())
      }
    }
    assertNoStages()
  }

  @Test
  fun `interrupted installer staging is removed without touching complete packages`() = runTest {
    manifest("mylib" to archive())
    resolver().use { resolver ->
      resolver.packageDir.resolve("mylib/.staging-abandoned").createDirectories().resolve("archive.tar.gz").writeText("partial")
      cache.resolve("dependencies-v2/views/.staging-abandoned").createDirectories().resolve("partial").writeText("partial")
      assertEquals("a", resolver.resolveAll().libraryDir.resolve("lib.so").readText())
      assertNoStages()
    }
  }

  @Test
  fun `nested files survive extraction and traversal is rejected`() = runTest {
    manifest("mylib" to archive(entries = mapOf("nested/lib.so" to "native".toByteArray(), "include/header.h" to "header".toByteArray())))
    resolver().use { resolver ->
      val installation = resolver.resolveAll()
      assertEquals("native", installation.libraryDir.resolve("lib.so").readText())
      assertEquals("header", installation.dependencyDir.resolve("mylib/include/header.h").readText())
    }
    manifest("mylib" to archive("unsafe", mapOf("../escape" to byteArrayOf(1))))
    resolver().use { resolver ->
      val error = assertFailsWith<DependencyResolutionException> { resolver.resolveAll() }
      assertEquals(DependencyFailureReason.INVALID_PACKAGE, error.reason)
    }
    assertNoStages()
  }

  @Test
  fun `checksum mismatch cannot publish a package`() = runTest {
    val ref = archive().copy(checksum = "0".repeat(64))
    manifest("mylib" to ref)
    resolver().use { resolver ->
      val error = assertFailsWith<DependencyResolutionException> { resolver.resolveAll() }
      assertEquals(DependencyFailureReason.CHECKSUM_FAILED, error.reason)
      assertFalse(error.transient)
      assertFalse(resolver.packageDir.resolve("mylib").resolve(ref.checksum).exists())
      assertFalse(resolver.libraryDir.exists())
    }
    assertNoStages()
  }

  @Test
  fun `invalid names and checksums are rejected before any installation`() = runTest {
    for ((name, checksum) in listOf(".." to "0".repeat(64), "../escape" to "0".repeat(64), "lib" to "", "lib" to "../escape")) {
      manifest(name to ArtifactReference("missing", checksum))
      resolver().use { resolver ->
        val error = assertFailsWith<DependencyResolutionException> { resolver.resolveAll() }
        assertEquals(DependencyFailureReason.INVALID_MANIFEST, error.reason)
        assertFalse(error.transient)
      }
    }
  }

  @Test
  fun `bridge package must include the platform bridge and libtorch dependencies`() = runTest {
    val libraries = listOf("libpytorch_agent_bridge-linux-x86_64.so", "libtorch.so", "libtorch_cpu.so", "libc10.so")
    for (missing in libraries + "none") {
      val ref = archive(missing.replace('.', '-'), libraries.filter { it != missing }.associateWith { byteArrayOf(1) })
      manifest("pytorch-agent-bridge" to ref)
      resolver(resources()).use { resolver ->
        if (missing == "none") {
          assertTrue(resolver.resolveAll().dependencyDir.resolve("pytorch-agent-bridge/libtorch.so").exists())
        } else {
          val error = assertFailsWith<DependencyResolutionException> { resolver.resolveAll() }
          assertEquals(DependencyFailureReason.INVALID_PACKAGE, error.reason)
        }
      }
    }
    assertNoStages()
  }

  @Test
  fun `library collisions fail instead of choosing a dependency arbitrarily`() = runTest {
    manifest("one" to archive("one"), "two" to archive("two"))
    resolver().use { resolver ->
      val error = assertFailsWith<DependencyResolutionException> { resolver.resolveAll() }
      assertEquals(DependencyFailureReason.INSTALL_FAILED, error.reason)
      assertFalse(resolver.dependencyDir.exists())
    }
    assertNoStages()
  }

  @Test
  fun `cancellation during download cleans staging and allows retry`() = runTest {
    val ref = archive()
    manifest("mylib" to ref)
    val downloading = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val transport = mockk<ArtifactStorage>(relaxed = true)
    coEvery { transport.download(any(), any(), any()) } coAnswers {
      Files.writeString(secondArg<Path>(), "partial")
      downloading.complete(Unit)
      release.await()
      secondArg<Path>()
    }
    var block = true
    resolver(factory = { if (block) transport else createArtifactStorage(it) }).use { resolver ->
      val job = launch { resolver.resolveAll() }
      downloading.await()
      job.cancelAndJoin()
      assertFalse(resolver.dependencyDir.exists())
      assertNoStages()
      block = false
      assertEquals("a", resolver.resolveAll().libraryDir.resolve("lib.so").readText())
    }
  }

  @Test
  fun `expired download access retries resolution rather than reusing the URL`() = runTest {
    manifest("mylib" to archive())
    val transport = mockk<ArtifactStorage>(relaxed = true)
    coEvery { transport.download(any(), any(), any()) } throws HttpStorageException(403, "expired-secret-url")
    var expired = true
    resolver(factory = { if (expired) transport else createArtifactStorage(it) }).use { resolver ->
      val error = assertFailsWith<DependencyResolutionException> { resolver.resolveAll() }
      assertTrue(error.transient)
      assertFalse(error.message!!.contains("secret"))
      expired = false
      resolver.resolveAll()
    }
    coVerify(exactly = 2) { assigner.resolveDependencies(any()) }
  }

  @Test
  fun `concurrent resolvers share one package without mutating either view`() = runTest {
    manifest("mylib" to archive())
    val downloads = AtomicInteger()
    val factory: (ArtifactStorageSpec) -> ArtifactStorage = { spec ->
      val actual = createArtifactStorage(spec)
      object : ArtifactStorage by actual {
        override suspend fun download(source: ArtifactReference, target: Path, maxBytes: Long?): Path {
          downloads.incrementAndGet()
          return actual.download(source, target, maxBytes)
        }
      }
    }
    resolver(factory = factory).use { first ->
      resolver(factory = factory).use { second ->
        val a = async(Dispatchers.Default) { first.resolveAll() }
        val b = async(Dispatchers.Default) { second.resolveAll() }
        val one = a.await()
        val two = b.await()
        assertEquals(one.dependencyDir.resolve("mylib").toRealPath(), two.dependencyDir.resolve("mylib").toRealPath())
        assertEquals(1, downloads.get())
      }
    }
    assertNoStages()
  }

  @Test
  @Tag("sandbox")
  fun `another process holding the installation lock blocks publication and waiting is cancellable`() = runTest {
    val ref = archive()
    val requested = CompletableDeferred<Unit>()
    coEvery { assigner.resolveDependencies(any()) } coAnswers {
      requested.complete(Unit)
      DependencyResolveResponse(storage, mapOf("mylib" to ref))
    }
    resolver().use { resolver ->
      val ready = temp.resolve("locked")
      val unlock = temp.resolve("unlock")
      val process = ProcessBuilder(
        Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", System.getProperty("java.class.path"),
        DependencyLockProcess::class.java.name, cache.resolve("dependencies-v2/install.lock").toString(), ready.toString(), unlock.toString(),
      ).redirectErrorStream(true).redirectOutput(temp.resolve("child.log").toFile()).start()
      try {
        withContext(Dispatchers.IO) {
          val deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos()
          while (!ready.exists()) {
            check(process.isAlive && System.nanoTime() < deadline) { temp.resolve("child.log").readText() }
            Thread.sleep(10)
          }
        }
        val job = launch(Dispatchers.Default) { resolver.resolveAll() }
        requested.await()
        withContext(Dispatchers.IO) { kotlinx.coroutines.delay(100) }
        assertFalse(job.isCompleted)
        assertFalse(resolver.dependencyDir.exists())
        job.cancelAndJoin()
        unlock.writeText("release")
        withContext(Dispatchers.IO) { assertTrue(process.waitFor(10, TimeUnit.SECONDS)) }
        assertEquals(0, process.exitValue())
        resolver.resolveAll()
      } finally {
        process.destroyForcibly()
      }
    }
    assertNoStages()
  }

  @Test
  fun `local bridge uses a private view and never modifies the source`() = runTest {
    val local = temp.resolve("local").createDirectories()
    local.resolve("libpytorch_agent_bridge-linux-x86_64.so").writeText("bridge")
    local.resolve("libtorch.so").writeText("torch")
    local.resolve("libtorch_cpu.so").writeText("cpu")
    local.resolve("libc10.so").writeText("c10")
    local.resolve("notes.txt").writeText("notes")
    resolver(local = local).use { resolver ->
      val result = resolver.resolveAll()
      assertEquals(local.toRealPath(), result.dependencyDir.resolve("pytorch-agent-bridge").toRealPath())
      assertEquals("torch", result.libraryDir.resolve("libtorch.so").readText())
      assertFalse(result.libraryDir.resolve("notes.txt").exists())
    }
    assertEquals("bridge", local.resolve("libpytorch_agent_bridge-linux-x86_64.so").readText())
    coVerify(exactly = 0) { assigner.resolveDependencies(any()) }
  }

  @Test
  fun `local bridge rejects empty directories play-only libraries and missing paths`() = runTest {
    val local = temp.resolve("local").createDirectories()
    for (path in listOf(local, temp.resolve("missing"))) {
      resolver(local = path).use { assertFailsWith<IllegalArgumentException> { it.resolveAll() } }
    }
    local.resolve("libpytorch_agent_bridge_play-linux-x86_64.so").writeText("play")
    resolver(local = local).use { assertFailsWith<IllegalArgumentException> { it.resolveAll() } }
  }

  @Test
  fun `local bridge requires the running platform and its nonempty dependencies`() = runTest {
    val platforms = listOf(
      Triple("linux", "amd64", "linux-x86_64.so"),
      Triple("linux", "x86_64", "linux-x86_64.so"),
      Triple("linux", "arm64", "linux-aarch64.so"),
      Triple("linux", "aarch64", "linux-aarch64.so"),
      Triple("macos", "arm64", "osx-aarch64.dylib"),
      Triple("macos", "aarch64", "osx-aarch64.dylib"),
    )
    for ((os, arch, suffix) in platforms) {
      val local = temp.resolve("$os-$arch").createDirectories()
      val ext = suffix.substringAfterLast('.')
      val bridge = "libpytorch_agent_bridge-$suffix"
      val required = listOf(bridge, "libtorch.$ext", "libtorch_cpu.$ext", "libc10.$ext")
      required.forEach { local.resolve(it).writeText("library") }
      local.resolve(bridge).toFile().delete()
      local.resolve("libpytorch_agent_bridge-foreign.$ext").writeText("foreign")
      resolver(local = local, platform = SystemCapabilities(os = os, arch = arch)).use { resolver ->
        val wrongPlatform = assertFailsWith<IllegalArgumentException> { resolver.resolveAll() }
        assertTrue(wrongPlatform.message.orEmpty().contains(bridge))
        local.resolve(bridge).writeText("bridge")
        for (library in required) {
          local.resolve(library).writeText("")
          val empty = assertFailsWith<IllegalArgumentException> { resolver.resolveAll() }
          assertTrue(empty.message.orEmpty().contains(library))
          Files.delete(local.resolve(library))
          assertFailsWith<IllegalArgumentException> { resolver.resolveAll() }
          local.resolve(library).writeText("library")
        }
        val result = resolver.resolveAll()
        assertEquals(local.toRealPath(), result.dependencyDir.resolve("pytorch-agent-bridge").toRealPath())
      }
    }
    coVerify(exactly = 0) { assigner.resolveDependencies(any()) }
    assertNoStages()
  }

  @Test
  fun `manifest cancellation is not converted into a resolution failure`() = runTest {
    coEvery { assigner.resolveDependencies(any()) } throws CancellationException("cancelled")
    resolver().use { assertFailsWith<CancellationException> { it.resolveAll() } }
  }
}

object DependencyLockProcess {
  @JvmStatic fun main(args: Array<String>) {
    java.nio.channels.FileChannel.open(Path.of(args[0]), java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE).use { channel ->
      channel.lock().use {
        Path.of(args[1]).writeText("locked")
        while (!Path.of(args[2]).exists()) Thread.sleep(10)
      }
    }
  }
}
