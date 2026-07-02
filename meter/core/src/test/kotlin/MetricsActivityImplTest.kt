package org.jetbrains.ifed.meter.core

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.temporal.failure.ApplicationFailure
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.api.MaxDownloadSizeExceededException
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.meter.api.temporal.FinishArgs
import org.jetbrains.ifed.meter.api.temporal.MetricsArgs
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertNotNull

class MetricsActivityImplTest {
  @TempDir
  lateinit var tmp: Path

  private val spec = ArtifactStorageSpec.Http("http://mock")

  @BeforeEach
  fun setUp() {
    mockkStatic("org.jetbrains.ifed.artifactStorage.factory.StorageFactoryKt")
  }

  @AfterEach
  fun tearDown() {
    unmockkStatic("org.jetbrains.ifed.artifactStorage.factory.StorageFactoryKt")
  }

  private fun args(backend: String = "stdout") = MetricsArgs(
    bundleArtifact = ArtifactReference("bundle.json", ""),
    storage = spec,
    step = 3,
    slot = "aggregate",
    project = "proj",
    runName = "run",
    backend = backend,
  )

  @Test
  fun oversizedDownloadIsNonRetryableAndCleansTemp() {
    val storage = mockk<ArtifactStorage>(relaxed = true)
    coEvery { storage.download(any(), any(), any()) } throws
      MaxDownloadSizeExceededException("too big")
    every { createArtifactStorage(spec) } returns storage

    val activity = MetricsActivityImpl(mapOf("stdout" to StdoutMetricsBackend()), tmp)
    val failure = assertThrows<ApplicationFailure> { activity.push(args()) }
    assertEquals("OversizedBundle", failure.type)
    assertTrue(failure.isNonRetryable)
    assertTrue(leftoverBundles().isEmpty())
  }

  @Test
  fun invalidBundleIsNonRetryableAndCleansTemp() {
    val storage = mockk<ArtifactStorage>(relaxed = true)
    coEvery { storage.download(any(), any(), any()) } answers {
      Files.writeString(secondArg<Path>(), """{"scalars":{"loss":"high"},"histograms":{}}""")
      secondArg()
    }
    every { createArtifactStorage(spec) } returns storage

    val activity = MetricsActivityImpl(mapOf("stdout" to StdoutMetricsBackend()), tmp)
    val failure = assertThrows<ApplicationFailure> { activity.push(args()) }
    assertEquals("InvalidBundle", failure.type)
    assertTrue(failure.isNonRetryable)
    assertTrue(leftoverBundles().isEmpty())
  }

  private fun leftoverBundles(): List<Path> =
    Files.newDirectoryStream(tmp, "metrics-*").use { it.toList() }

  @Test
  fun happyPathInvokesBackendWithParsedValues() {
    val storage = mockk<ArtifactStorage>(relaxed = true)
    coEvery { storage.download(any(), any(), any()) } answers {
      Files.writeString(
        secondArg<Path>(),
        """{"scalars":{"loss":0.25},"histograms":{"grad":[1.0,2.0]}}"""
      )
      secondArg()
    }
    every { createArtifactStorage(spec) } returns storage

    val capturing = CapturingBackend()
    val activity = MetricsActivityImpl(mapOf("capture" to capturing), tmp)
    activity.push(args(backend = "capture"))

    val env = assertNotNull(capturing.envelope)
    assertEquals(mapOf("loss" to 0.25), env.scalars)
    assertEquals(listOf(1.0, 2.0), env.histograms["grad"])
    assertEquals(3L, capturing.step)
    assertEquals("aggregate", capturing.slot)
  }

  @Test
  fun finishDispatchesToRegisteredBackend() {
    val capturing = CapturingBackend()
    val activity = MetricsActivityImpl(mapOf("capture" to capturing), tmp)
    activity.finish(FinishArgs(project = "my-proj", runName = "run-42", backend = "capture"))

    assertEquals("my-proj", capturing.finishedProject)
    assertEquals("run-42", capturing.finishedRunName)
  }

  @Test
  fun finishWithUnregisteredBackendIsNonRetryable() {
    val activity = MetricsActivityImpl(mapOf("stdout" to StdoutMetricsBackend()), tmp)
    val failure = assertThrows<ApplicationFailure> {
      activity.finish(FinishArgs(project = "p", runName = "r", backend = "unknown"))
    }
    assertEquals("UnknownBackend", failure.type)
    assertTrue(failure.isNonRetryable)
  }

  private class CapturingBackend : MetricsBackend {
    var envelope: Envelope? = null
    var step: Long = -1
    var slot: String? = null
    var finishedProject: String? = null
    var finishedRunName: String? = null

    override fun push(project: String, runName: String, step: Long, slot: String, bundle: Path) {
      this.step = step
      this.slot = slot
      envelope = ValidatingMetricsParser.parse(bundle)
    }

    override fun finish(project: String, runName: String) {
      finishedProject = project
      finishedRunName = runName
    }
  }
}
