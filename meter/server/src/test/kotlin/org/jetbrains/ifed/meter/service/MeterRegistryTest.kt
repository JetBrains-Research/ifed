package org.jetbrains.ifed.meter.service

import org.jetbrains.ifed.meter.core.TrackioBackendConfig
import org.jetbrains.ifed.meter.core.StdoutMetricsBackend
import org.jetbrains.ifed.meter.core.TrackioMetricsBackend
import org.jetbrains.ifed.meter.core.MeterBridge
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MeterRegistryTest {

  // --- trackioConfigFromEnv: env-var parsing ---

  @Test
  fun trackioConfigFromEnvReturnsNullWhenNoEnvVarsSet() {
    // simulate missing TRACKIO_SPACE_ID and TRACKIO_SERVER_URL
    val result = parseTrackioConfig(spaceId = null, serverUrl = null, allowedHosts = null)
    assertNull(result)
  }

  @Test
  fun trackioConfigFromEnvUsesSpaceId() {
    val config = parseTrackioConfig(spaceId = "owner/repo", serverUrl = null, allowedHosts = null)
    assertNotNull(config)
    assertEquals("owner/repo", config!!.spaceId)
    assertNull(config.serverUrl)
  }

  @Test
  fun trackioConfigFromEnvUsesServerUrl() {
    val config = parseTrackioConfig(spaceId = null, serverUrl = "http://trackio.internal", allowedHosts = "trackio.internal")
    assertNotNull(config)
    assertEquals("http://trackio.internal", config!!.serverUrl)
    assertNull(config.spaceId)
  }

  @Test
  fun trackioConfigFromEnvParsesCommaDelimitedAllowedHosts() {
    val config = parseTrackioConfig(
      spaceId = null,
      serverUrl = "http://a.internal",
      allowedHosts = "a.internal, b.internal , c.internal",
    )
    assertNotNull(config)
    assertEquals(setOf("a.internal", "b.internal", "c.internal"), config!!.allowedHosts)
  }

  @Test
  fun trackioConfigFromEnvTrimsWhitespaceFromHosts() {
    val config = parseTrackioConfig(
      spaceId = null,
      serverUrl = "http://x.internal",
      allowedHosts = "  x.internal  ",
    )
    assertNotNull(config)
    assertEquals(setOf("x.internal"), config!!.allowedHosts)
  }

  @Test
  fun trackioConfigFromEnvFiltersEmptyHostEntries() {
    val config = parseTrackioConfig(
      spaceId = null,
      serverUrl = "http://x.internal",
      allowedHosts = "x.internal,,",
    )
    assertNotNull(config)
    assertEquals(setOf("x.internal"), config!!.allowedHosts)
  }

  @Test
  fun trackioConfigFromEnvAllowedHostsIsEmptySetWhenNotSet() {
    val config = parseTrackioConfig(spaceId = "owner/repo", serverUrl = null, allowedHosts = null)
    assertNotNull(config)
    assertTrue(config!!.allowedHosts.isEmpty())
  }

  // --- Backend map shape: stdout always present, trackio only when a backend is supplied ---

  @Test
  fun backendMapContainsOnlyStdoutWhenTrackioAbsent() {
    val backends = MeterService.buildBackends(trackio = null)
    assertEquals(setOf("stdout"), backends.keys)
  }

  @Test
  fun backendMapContainsStdoutAndTrackioWhenPresent() {
    val backends = MeterService.buildBackends(trackioBackend())
    assertEquals(setOf("stdout", "trackio"), backends.keys)
  }

  @Test
  fun backendMapStdoutEntryIsStdoutMetricsBackend() {
    val backends = MeterService.buildBackends(trackio = null)
    assertTrue(backends["stdout"] is StdoutMetricsBackend)
  }

  @Test
  fun backendMapTrackioEntryIsTrackioMetricsBackend() {
    val backends = MeterService.buildBackends(trackioBackend())
    assertTrue(backends["trackio"] is TrackioMetricsBackend)
  }

  private fun trackioBackend() = TrackioMetricsBackend(
    NoOpBridge,
    TrackioBackendConfig(spaceId = "owner/repo", serverUrl = null, allowedHosts = emptySet()),
  )

  private fun parseTrackioConfig(spaceId: String?, serverUrl: String?, allowedHosts: String?): TrackioBackendConfig? {
    val env = mapOf(
      "TRACKIO_SPACE_ID" to spaceId,
      "TRACKIO_SERVER_URL" to serverUrl,
      "TRACKIO_ALLOWED_HOSTS" to allowedHosts,
    )
    return MeterContext.trackioConfigFromEnv { env[it] }
  }

  private object NoOpBridge : MeterBridge {
    override fun push(contextJson: String) = Unit
    override fun finish(contextJson: String) = Unit
  }
}
