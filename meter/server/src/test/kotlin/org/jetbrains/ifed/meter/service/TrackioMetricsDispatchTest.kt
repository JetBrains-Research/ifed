package org.jetbrains.ifed.meter.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.temporal.failure.ApplicationFailure
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.meter.api.temporal.MetricsArgs
import org.jetbrains.ifed.meter.core.MetricsActivityImpl
import org.jetbrains.ifed.meter.core.MeterBridge
import org.jetbrains.ifed.meter.core.TrackioBackendConfig
import org.jetbrains.ifed.meter.core.TrackioMetricsBackend
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlinx.coroutines.runBlocking

class TrackioMetricsDispatchTest {
  @TempDir
  lateinit var storageRoot: Path

  @TempDir
  lateinit var activityTmp: Path

  private val mapper = jacksonObjectMapper()

  private fun uploadBundle(content: String): ArtifactReference {
    val spec = ArtifactStorageSpec.Fs(storageRoot)
    val storage = createArtifactStorage(spec)
    return runBlocking { storage.upload(writeBundleFile(content), "bundle.json") }
  }

  private fun writeBundleFile(content: String): Path {
    val f = storageRoot.resolve("input-bundle.json")
    f.toFile().writeText(content)
    return f
  }

  private fun fsSpec() = ArtifactStorageSpec.Fs(storageRoot)

  private fun args(ref: ArtifactReference, backend: String = "trackio") = MetricsArgs(
    bundleArtifact = ref,
    storage = fsSpec(),
    step = 7L,
    slot = "aggregate",
    project = "my-project",
    runName = "run-42",
    backend = backend,
  )

  // --- Happy path: full dispatch chain with spaceId config ---

  @Test
  fun fullDispatchChainDeliversCorrectContextJsonViaFsStorage() {
    val bundleJson = """{"scalars":{"loss":0.5,"acc":0.9},"histograms":{"grads":[0.1,0.2]}}"""
    val ref = uploadBundle(bundleJson)
    val fake = FakeBridge()
    val backends = MeterService.buildBackends(
      TrackioMetricsBackend(fake, TrackioBackendConfig(spaceId = "owner/repo", serverUrl = null, allowedHosts = emptySet())),
    )
    val activity = MetricsActivityImpl(backends, activityTmp)

    activity.push(args(ref))

    val ctx = mapper.readTree(requireNotNull(fake.lastContextJson) { "bridge was not called" })
    assertEquals("my-project", ctx.get("project").textValue())
    assertEquals("run-42", ctx.get("run_name").textValue())
    assertEquals("trackio", ctx.get("backend").textValue())
    assertEquals("aggregate", ctx.get("slot").textValue())
    assertEquals("owner/repo", ctx.get("space_id").textValue())
    assertFalse(ctx.has("server_url"), "server_url must be absent when spaceId is configured")
    // step must be a JSON integer, not a float or string
    val stepNode = ctx.get("step")
    assertTrue(stepNode.isIntegralNumber, "step must be an integral JSON number")
    assertFalse(stepNode.isFloatingPointNumber)
    assertFalse(stepNode.isTextual)
    assertEquals(7L, stepNode.longValue())
    // scalars present; histograms forwarded in context JSON
    assertTrue(ctx.get("scalars").isObject)
    assertEquals(0.5, ctx.get("scalars").get("loss").doubleValue(), 1e-9)
    assertEquals(0.9, ctx.get("scalars").get("acc").doubleValue(), 1e-9)
    assertTrue(ctx.has("histograms"), "histograms must be forwarded in the context JSON")
    val grads = ctx.get("histograms").get("grads")
    assertTrue(grads.isArray)
    assertEquals(2, grads.size())
  }

  // --- Happy path: serverUrl config path dispatches through the same chain ---

  @Test
  fun fullDispatchChainWithServerUrlConfigDeliversServerUrlInContext() {
    val ref = uploadBundle("""{"scalars":{"loss":0.1},"histograms":{}}""")
    val fake = FakeBridge()
    val backends = MeterService.buildBackends(
      TrackioMetricsBackend(
        fake,
        TrackioBackendConfig(
          spaceId = null,
          serverUrl = "http://trackio.internal/api",
          allowedHosts = setOf("trackio.internal"),
        ),
      ),
    )
    val activity = MetricsActivityImpl(backends, activityTmp)

    activity.push(args(ref))

    val ctx = mapper.readTree(requireNotNull(fake.lastContextJson))
    assertEquals("http://trackio.internal/api", ctx.get("server_url").textValue())
    assertFalse(ctx.has("space_id"), "space_id must be absent when serverUrl is configured")
    assertEquals("trackio", ctx.get("backend").textValue())
  }

  // --- Unknown backend: trackio request when trackio config absent is non-retryable ---

  @Test
  fun trackioRequestWithNoTrackioConfigIsNonRetryable() {
    val ref = uploadBundle("""{"scalars":{"loss":0.1},"histograms":{}}""")
    // registry with no trackio backend → only "stdout" registered
    val backends = MeterService.buildBackends(trackio = null)
    val activity = MetricsActivityImpl(backends, activityTmp)

    val failure = assertThrows<ApplicationFailure> { activity.push(args(ref, backend = "trackio")) }
    assertEquals("UnknownBackend", failure.type)
    assertTrue(failure.isNonRetryable)
  }

  // --- Fake bridge ---

  private class FakeBridge : MeterBridge {
    var lastContextJson: String? = null
    var lastFinishContextJson: String? = null

    override fun push(contextJson: String) {
      lastContextJson = contextJson
    }

    override fun finish(contextJson: String) {
      lastFinishContextJson = contextJson
    }
  }
}
