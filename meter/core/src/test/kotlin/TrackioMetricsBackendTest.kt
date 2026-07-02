package org.jetbrains.ifed.meter.core

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.temporal.failure.ApplicationFailure
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class TrackioMetricsBackendTest {
  @TempDir
  lateinit var tmp: Path

  private val mapper = jacksonObjectMapper()

  private fun bundle(json: String): Path {
    val f = Files.createTempFile(tmp, "bundle-", ".json")
    Files.writeString(f, json)
    return f
  }

  private fun spaceIdConfig(spaceId: String = "owner/repo") =
    TrackioBackendConfig(spaceId = spaceId, serverUrl = null, allowedHosts = emptySet())

  private fun serverUrlConfig(
    serverUrl: String = "http://trackio.internal/api",
    allowedHosts: Set<String> = setOf("trackio.internal"),
  ) = TrackioBackendConfig(spaceId = null, serverUrl = serverUrl, allowedHosts = allowedHosts)

  // --- Happy path: context JSON shape with spaceId ---

  @Test
  fun contextJsonContainsProjectAndRunName() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())
    backend.push("my-project", "run-1", 5L, "aggregate", bundle("""{"scalars":{"loss":0.5},"histograms":{}}"""))

    val node = mapper.readTree(fake.lastContextJson)
    assertEquals("my-project", node.get("project").textValue())
    assertEquals("run-1", node.get("run_name").textValue())
  }

  @Test
  fun contextJsonUsesSnakeCaseRunName() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())
    backend.push("p", "r", 1L, "aggregate", bundle("""{"scalars":{"loss":0.1},"histograms":{}}"""))

    val node = mapper.readTree(fake.lastContextJson)
    // run_name must be present; runName must not be present
    assertTrue(node.has("run_name"))
    assertFalse(node.has("runName"))
  }

  @Test
  fun contextJsonBackendFieldIsTrackio() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())
    backend.push("p", "r", 1L, "aggregate", bundle("""{"scalars":{"loss":0.1},"histograms":{}}"""))

    val node = mapper.readTree(fake.lastContextJson)
    assertEquals("trackio", node.get("backend").textValue())
  }

  // --- CONTRACT SHAPE: step must be a JSON integer, not string or float ---

  @Test
  fun stepIsJsonIntegerToken() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())
    backend.push("p", "r", 42L, "aggregate", bundle("""{"scalars":{"loss":0.1},"histograms":{}}"""))

    val node = mapper.readTree(fake.lastContextJson)
    val stepNode = node.get("step")
    assertTrue(stepNode.isIntegralNumber, "step must be an integral JSON number, was: ${stepNode.nodeType}")
    assertFalse(stepNode.isTextual, "step must not be a string")
    assertFalse(stepNode.isFloatingPointNumber, "step must not be a float")
    assertEquals(42L, stepNode.longValue())
  }

  @Test
  fun stepValueMatchesInput() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())
    backend.push("p", "r", 999L, "aggregate", bundle("""{"scalars":{},"histograms":{}}"""))

    val node = mapper.readTree(fake.lastContextJson)
    assertEquals(999L, node.get("step").longValue())
  }

  @Test
  fun stepZeroIsIntegerNotFloat() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())
    backend.push("p", "r", 0L, "aggregate", bundle("""{"scalars":{},"histograms":{}}"""))

    val node = mapper.readTree(fake.lastContextJson)
    assertTrue(node.get("step").isIntegralNumber)
    assertEquals(0L, node.get("step").longValue())
  }

  // --- Happy path: scalars in context JSON; histograms forwarded ---

  @Test
  fun scalarsArePresentInContextJson() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())
    backend.push("p", "r", 1L, "aggregate", bundle("""{"scalars":{"loss":0.25,"acc":0.9},"histograms":{}}"""))

    val node = mapper.readTree(fake.lastContextJson)
    val scalars = node.get("scalars")
    assertTrue(scalars.isObject)
    assertEquals(0.25, scalars.get("loss").doubleValue(), 1e-9)
    assertEquals(0.9, scalars.get("acc").doubleValue(), 1e-9)
  }

  @Test
  fun histogramsAreForwardedInContextJson() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())
    backend.push("p", "r", 1L, "aggregate", bundle("""{"scalars":{},"histograms":{"grad":[1.0,2.0,3.0]}}"""))

    val node = mapper.readTree(fake.lastContextJson)
    assertTrue(node.has("histograms"), "histograms must be forwarded in context JSON")
    val hist = node.get("histograms")
    assertTrue(hist.isObject)
    val grad = hist.get("grad")
    assertTrue(grad.isArray)
    assertEquals(3, grad.size())
    assertEquals(1.0, grad.get(0).doubleValue(), 1e-9)
    assertEquals(2.0, grad.get(1).doubleValue(), 1e-9)
    assertEquals(3.0, grad.get(2).doubleValue(), 1e-9)
  }

  @Test
  fun histogramEdgesIncludedInContextJsonWhenPresent() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())
    backend.push(
      "p", "r", 1L, "aggregate",
      bundle("""{"scalars":{},"histograms":{"grad":[1.0,2.0,3.0]},"histogram_edges":{"grad":[0.0,1.0,2.0,3.0]}}"""),
    )

    val node = mapper.readTree(fake.lastContextJson)
    assertTrue(node.has("histogram_edges"), "histogram_edges must be emitted when non-empty")
    val edges = node.get("histogram_edges").get("grad")
    assertEquals(4, edges.size())
    assertEquals(0.0, edges.get(0).doubleValue(), 1e-9)
    assertEquals(3.0, edges.get(3).doubleValue(), 1e-9)
  }

  @Test
  fun histogramEdgesOmittedFromContextJsonWhenEmpty() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())
    backend.push("p", "r", 1L, "aggregate", bundle("""{"scalars":{},"histograms":{"grad":[1.0,2.0]}}"""))

    val node = mapper.readTree(fake.lastContextJson)
    assertFalse(node.has("histogram_edges"), "histogram_edges must be omitted when no edges provided")
  }

  // --- spaceId XOR serverUrl in context JSON ---

  @Test
  fun spaceIdConfigEmitsSpaceIdAndNoServerUrl() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig("owner/myrepo"))
    backend.push("p", "r", 1L, "aggregate", bundle("""{"scalars":{},"histograms":{}}"""))

    val node = mapper.readTree(fake.lastContextJson)
    assertEquals("owner/myrepo", node.get("space_id").textValue())
    assertFalse(node.has("server_url"), "server_url must be absent when spaceId is configured")
  }

  @Test
  fun serverUrlConfigEmitsServerUrlAndNoSpaceId() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, serverUrlConfig())
    backend.push("p", "r", 1L, "aggregate", bundle("""{"scalars":{},"histograms":{}}"""))

    val node = mapper.readTree(fake.lastContextJson)
    assertEquals("http://trackio.internal/api", node.get("server_url").textValue())
    assertFalse(node.has("space_id"), "space_id must be absent when serverUrl is configured")
  }

  // --- SSRF: server_url host not allowlisted ---

  @Test
  fun serverUrlHostNotAllowlistedIsNonRetryableAndBridgeNotCalled() {
    val fake = FakeMeterBridge()
    val config = TrackioBackendConfig(
      spaceId = null,
      serverUrl = "http://evil.example.com/api",
      allowedHosts = setOf("trackio.internal"),
    )
    val backend = TrackioMetricsBackend(fake, config)

    val failure = assertThrows<ApplicationFailure> {
      backend.push("p", "r", 1L, "aggregate", bundle("""{"scalars":{},"histograms":{}}"""))
    }
    assertTrue(failure.isNonRetryable)
    assertNull(fake.lastContextJson, "bridge must not be called when host is not allowlisted")
  }

  @Test
  fun serverUrlHostNotAllowlistedHasExpectedFailureType() {
    val fake = FakeMeterBridge()
    val config = TrackioBackendConfig(
      spaceId = null,
      serverUrl = "http://evil.example.com/api",
      allowedHosts = setOf("trackio.internal"),
    )
    val backend = TrackioMetricsBackend(fake, config)

    val failure = assertThrows<ApplicationFailure> {
      backend.push("p", "r", 1L, "aggregate", bundle("""{"scalars":{},"histograms":{}}"""))
    }
    assertEquals("ServerUrlNotAllowed", failure.type)
  }

  // --- SSRF: server_url host IS allowlisted (positive control) ---

  @Test
  fun serverUrlHostInAllowlistCallsBridge() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, serverUrlConfig("http://trackio.internal/push", setOf("trackio.internal")))
    backend.push("p", "r", 1L, "aggregate", bundle("""{"scalars":{},"histograms":{}}"""))

    assertTrue(fake.called, "bridge must be called when host is in allow-list")
  }

  // --- SSRF: malformed server_url ---

  @Test
  fun malformedServerUrlIsNonRetryable() {
    val fake = FakeMeterBridge()
    // A URL with no valid host parses to null host via URI
    val config = TrackioBackendConfig(
      spaceId = null,
      serverUrl = "not-a-url",
      allowedHosts = setOf("trackio.internal"),
    )
    val backend = TrackioMetricsBackend(fake, config)

    val failure = assertThrows<ApplicationFailure> {
      backend.push("p", "r", 1L, "aggregate", bundle("""{"scalars":{},"histograms":{}}"""))
    }
    assertTrue(failure.isNonRetryable)
    assertNull(fake.lastContextJson)
  }

  // --- space_id URL-shaped rejected ---

  @Test
  fun spaceIdWithSchemePrefixIsNonRetryable() {
    val fake = FakeMeterBridge()
    val config = TrackioBackendConfig(spaceId = "https://evil.com/x", serverUrl = null, allowedHosts = emptySet())
    val backend = TrackioMetricsBackend(fake, config)

    val failure = assertThrows<ApplicationFailure> {
      backend.push("p", "r", 1L, "aggregate", bundle("""{"scalars":{},"histograms":{}}"""))
    }
    assertTrue(failure.isNonRetryable)
    assertEquals("InvalidSpaceId", failure.type)
    assertNull(fake.lastContextJson, "bridge must not be called for URL-shaped spaceId")
  }

  @Test
  fun spaceIdWithHttpPrefixIsNonRetryable() {
    val fake = FakeMeterBridge()
    val config = TrackioBackendConfig(spaceId = "http://evil.com/repo", serverUrl = null, allowedHosts = emptySet())
    val backend = TrackioMetricsBackend(fake, config)

    val failure = assertThrows<ApplicationFailure> {
      backend.push("p", "r", 1L, "aggregate", bundle("""{"scalars":{},"histograms":{}}"""))
    }
    assertEquals("InvalidSpaceId", failure.type)
  }

  @Test
  fun spaceIdWithMultipleSlashesIsNonRetryable() {
    val fake = FakeMeterBridge()
    val config = TrackioBackendConfig(spaceId = "owner/repo/extra", serverUrl = null, allowedHosts = emptySet())
    val backend = TrackioMetricsBackend(fake, config)

    val failure = assertThrows<ApplicationFailure> {
      backend.push("p", "r", 1L, "aggregate", bundle("""{"scalars":{},"histograms":{}}"""))
    }
    assertEquals("InvalidSpaceId", failure.type)
  }

  @Test
  fun validSpaceIdOwnerSlashNameIsAccepted() {
    val fake = FakeMeterBridge()
    val config = TrackioBackendConfig(spaceId = "owner/name", serverUrl = null, allowedHosts = emptySet())
    val backend = TrackioMetricsBackend(fake, config)

    backend.push("p", "r", 1L, "aggregate", bundle("""{"scalars":{},"histograms":{}}"""))
    assertTrue(fake.called, "valid owner/name spaceId must be accepted")
  }

  // --- Egress key sanitization: control chars in scalar keys ---

  @Test
  fun scalarKeyWithTabCharIsNonRetryableAndBridgeNotCalled() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())
    // JSON escape sequence \t produces a tab character (0x09 < 0x20) in the parsed key
    val b = bundle("""{"scalars":{"\tloss":1.0},"histograms":{}}""")

    assertThrows<MetricsValidationException> {
      backend.push("p", "r", 1L, "aggregate", b)
    }
    assertNull(fake.lastContextJson, "bridge must not be called when a key has control chars")
  }

  @Test
  fun scalarKeyWithNewlineCharIsNonRetryableAndBridgeNotCalled() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())
    // \n is 0x0A < 0x20
    val b = bundle("{\"scalars\":{\"a\\nb\":1.0},\"histograms\":{}}")

    assertThrows<MetricsValidationException> {
      backend.push("p", "r", 1L, "aggregate", b)
    }
    assertNull(fake.lastContextJson)
  }

  @Test
  fun histogramKeyWithControlCharIsNonRetryableAndBridgeNotCalled() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())
    // \r is 0x0D < 0x20
    val b = bundle("{\"scalars\":{},\"histograms\":{\"grad\\r\":[1.0]}}")

    assertThrows<MetricsValidationException> {
      backend.push("p", "r", 1L, "aggregate", b)
    }
    assertNull(fake.lastContextJson)
  }

  @Test
  fun scalarKeyWithoutControlCharsIsAccepted() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())
    backend.push("p", "r", 1L, "aggregate", bundle("""{"scalars":{"loss/train":0.5},"histograms":{}}"""))

    assertTrue(fake.called, "clean key with slash must be accepted")
  }

  // --- Config validation: neither or both spaceId/serverUrl ---

  @Test
  fun configWithNeitherSpaceIdNorServerUrlThrowsAtConstruction() {
    assertThrows<IllegalArgumentException> {
      TrackioBackendConfig(spaceId = null, serverUrl = null, allowedHosts = emptySet())
    }
  }

  @Test
  fun configWithBothSpaceIdAndServerUrlThrowsAtConstruction() {
    assertThrows<IllegalArgumentException> {
      TrackioBackendConfig(
        spaceId = "owner/repo",
        serverUrl = "http://trackio.internal",
        allowedHosts = setOf("trackio.internal"),
      )
    }
  }

  // --- Traceback redaction: server_url scrubbed from rethrown exception ---

  @Test
  fun bridgeThrowingWithServerUrlInMessageIsScrubbedOnRethrow() {
    val serverUrl = "http://trackio.internal:7899"
    val throwingBridge = ThrowingMeterBridge("connection refused to $serverUrl some stack")
    val config = TrackioBackendConfig(
      spaceId = null,
      serverUrl = serverUrl,
      allowedHosts = setOf("trackio.internal"),
    )
    val backend = TrackioMetricsBackend(throwingBridge, config)

    val ex = assertThrows<RuntimeException> {
      backend.push("p", "r", 0L, "aggregate", bundle("""{"scalars":{"loss":0.1},"histograms":{}}"""))
    }
    assertFalse(ex.message?.contains("trackio.internal") == true, "rethrown message must not contain server host")
    assertFalse(ex.message?.contains(serverUrl) == true, "rethrown message must not contain server_url")
  }

  @Test
  fun bridgeThrowingWithSpaceIdInMessageIsScrubbedOnRethrow() {
    val spaceId = "owner/secret-repo"
    val throwingBridge = ThrowingMeterBridge("failed to push to $spaceId reason=timeout")
    val config = TrackioBackendConfig(spaceId = spaceId, serverUrl = null, allowedHosts = emptySet())
    val backend = TrackioMetricsBackend(throwingBridge, config)

    val ex = assertThrows<RuntimeException> {
      backend.push("p", "r", 0L, "aggregate", bundle("""{"scalars":{"loss":0.1},"histograms":{}}"""))
    }
    assertFalse(ex.message?.contains(spaceId) == true, "rethrown message must not contain space_id")
  }

  // --- Redaction preserves retryability: rethrown exception must not be ApplicationFailure ---

  @Test
  fun bridgeFailureRethrownAsRetryableNotApplicationFailure() {
    val throwingBridge = ThrowingMeterBridge("transient error http://trackio.internal:7899")
    val config = TrackioBackendConfig(
      spaceId = null,
      serverUrl = "http://trackio.internal:7899",
      allowedHosts = setOf("trackio.internal"),
    )
    val backend = TrackioMetricsBackend(throwingBridge, config)

    val ex = assertThrows<RuntimeException> {
      backend.push("p", "r", 0L, "aggregate", bundle("""{"scalars":{"loss":0.1},"histograms":{}}"""))
    }
    assertFalse(ex is ApplicationFailure, "scrubbed exception must not be ApplicationFailure (must stay retryable)")
  }

  @Test
  fun successfulPushCallsBridgeWithoutThrowing() {
    val fake = FakeMeterBridge()
    val config = TrackioBackendConfig(
      spaceId = null,
      serverUrl = "http://trackio.internal:7899",
      allowedHosts = setOf("trackio.internal"),
    )
    val backend = TrackioMetricsBackend(fake, config)

    backend.push("p", "r", 0L, "aggregate", bundle("""{"scalars":{"loss":0.1},"histograms":{}}"""))
    assertTrue(fake.called, "bridge must be called on success")
  }

  // --- Scheme rejection: non-http/https schemes are non-retryable and bridge is not called ---

  @Test
  fun fileSchemeServerUrlIsNonRetryableAndBridgeNotCalled() {
    val fake = FakeMeterBridge()
    val config = TrackioBackendConfig(
      spaceId = null,
      serverUrl = "file:///etc/passwd",
      allowedHosts = setOf(""),
    )
    val backend = TrackioMetricsBackend(fake, config)

    val failure = assertThrows<ApplicationFailure> {
      backend.push("p", "r", 0L, "aggregate", bundle("""{"scalars":{},"histograms":{}}"""))
    }
    assertTrue(failure.isNonRetryable)
    assertEquals("InvalidServerUrl", failure.type)
    assertNull(fake.lastContextJson, "bridge must not be called when scheme is rejected")
  }

  @Test
  fun gopherSchemeServerUrlIsNonRetryable() {
    val fake = FakeMeterBridge()
    val config = TrackioBackendConfig(
      spaceId = null,
      serverUrl = "gopher://trackio.internal/resource",
      allowedHosts = setOf("trackio.internal"),
    )
    val backend = TrackioMetricsBackend(fake, config)

    val failure = assertThrows<ApplicationFailure> {
      backend.push("p", "r", 0L, "aggregate", bundle("""{"scalars":{},"histograms":{}}"""))
    }
    assertTrue(failure.isNonRetryable)
    assertEquals("InvalidServerUrl", failure.type)
  }

  @Test
  fun ftpSchemeServerUrlIsNonRetryable() {
    val fake = FakeMeterBridge()
    val config = TrackioBackendConfig(
      spaceId = null,
      serverUrl = "ftp://trackio.internal/path",
      allowedHosts = setOf("trackio.internal"),
    )
    val backend = TrackioMetricsBackend(fake, config)

    val failure = assertThrows<ApplicationFailure> {
      backend.push("p", "r", 0L, "aggregate", bundle("""{"scalars":{},"histograms":{}}"""))
    }
    assertTrue(failure.isNonRetryable)
    assertEquals("InvalidServerUrl", failure.type)
  }

  @Test
  fun httpSchemeWithAllowlistedHostPassesToBridge() {
    val fake = FakeMeterBridge()
    val config = TrackioBackendConfig(
      spaceId = null,
      serverUrl = "http://trackio.internal:7899",
      allowedHosts = setOf("trackio.internal"),
    )
    val backend = TrackioMetricsBackend(fake, config)

    backend.push("p", "r", 0L, "aggregate", bundle("""{"scalars":{"loss":0.1},"histograms":{}}"""))
    assertTrue(fake.called, "http with allowlisted host must reach the bridge")
  }

  @Test
  fun httpsSchemeWithAllowlistedHostPassesToBridge() {
    val fake = FakeMeterBridge()
    val config = TrackioBackendConfig(
      spaceId = null,
      serverUrl = "https://trackio.internal/api",
      allowedHosts = setOf("trackio.internal"),
    )
    val backend = TrackioMetricsBackend(fake, config)

    backend.push("p", "r", 0L, "aggregate", bundle("""{"scalars":{"loss":0.1},"histograms":{}}"""))
    assertTrue(fake.called, "https with allowlisted host must reach the bridge")
  }

  // --- requireSafeProject: project is a task-controlled path fragment ---

  @Test
  fun projectWithSlashIsNonRetryableAndBridgeNotCalled() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())

    val failure = assertThrows<ApplicationFailure> {
      backend.push("a/b", "run", 0L, "aggregate", bundle("""{"scalars":{},"histograms":{}}"""))
    }
    assertTrue(failure.isNonRetryable)
    assertEquals("InvalidProject", failure.type)
    assertNull(fake.lastContextJson, "bridge must not be called for project with slash")
  }

  @Test
  fun projectWithPathTraversalIsNonRetryableAndBridgeNotCalled() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())

    val failure = assertThrows<ApplicationFailure> {
      backend.push("../etc", "run", 0L, "aggregate", bundle("""{"scalars":{},"histograms":{}}"""))
    }
    assertTrue(failure.isNonRetryable)
    assertEquals("InvalidProject", failure.type)
    assertNull(fake.lastContextJson, "bridge must not be called for path-traversal project")
  }

  @Test
  fun emptyProjectIsNonRetryableAndBridgeNotCalled() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())

    val failure = assertThrows<ApplicationFailure> {
      backend.push("", "run", 0L, "aggregate", bundle("""{"scalars":{},"histograms":{}}"""))
    }
    assertTrue(failure.isNonRetryable)
    assertEquals("InvalidProject", failure.type)
    assertNull(fake.lastContextJson, "bridge must not be called for empty project")
  }

  @Test
  fun projectWithWhitespaceIsNonRetryableAndBridgeNotCalled() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())

    val failure = assertThrows<ApplicationFailure> {
      backend.push("a b", "run", 0L, "aggregate", bundle("""{"scalars":{},"histograms":{}}"""))
    }
    assertTrue(failure.isNonRetryable)
    assertEquals("InvalidProject", failure.type)
    assertNull(fake.lastContextJson, "bridge must not be called for project with whitespace")
  }

  @Test
  fun projectWithControlCharIsNonRetryableAndBridgeNotCalled() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())
    val projectWithCtrl = "ab"  // 0x02 is outside [A-Za-z0-9._-]

    val failure = assertThrows<ApplicationFailure> {
      backend.push(projectWithCtrl, "run", 0L, "aggregate", bundle("""{"scalars":{},"histograms":{}}"""))
    }
    assertTrue(failure.isNonRetryable)
    assertEquals("InvalidProject", failure.type)
    assertNull(fake.lastContextJson, "bridge must not be called for project with control char")
  }

  @Test
  fun validProjectSlugCallsBridge() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())

    backend.push("churn-v3", "run", 0L, "aggregate", bundle("""{"scalars":{},"histograms":{}}"""))
    assertTrue(fake.called, "valid slug must reach the bridge")
  }

  @Test
  fun validProjectWithDotsUnderscoresAndDigitsCallsBridge() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())

    backend.push("a.b_c-1", "run", 0L, "aggregate", bundle("""{"scalars":{},"histograms":{}}"""))
    assertTrue(fake.called, "slug with dots/underscores/digits must reach the bridge")
  }

  @Test
  fun singleCharAlphanumericProjectCallsBridge() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())

    backend.push("a", "run", 0L, "aggregate", bundle("""{"scalars":{},"histograms":{}}"""))
    assertTrue(fake.called, "single-char alphanumeric project must reach the bridge")
  }

  @Test
  fun currentDirProjectIsNonRetryableAndBridgeNotCalled() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())

    val failure = assertThrows<ApplicationFailure> {
      backend.push(".", "run", 0L, "aggregate", bundle("""{"scalars":{},"histograms":{}}"""))
    }
    assertTrue(failure.isNonRetryable)
    assertEquals("InvalidProject", failure.type)
    assertNull(fake.lastContextJson, "bridge must not be called for '.' project")
  }

  @Test
  fun parentDirProjectIsNonRetryableAndBridgeNotCalled() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())

    val failure = assertThrows<ApplicationFailure> {
      backend.push("..", "run", 0L, "aggregate", bundle("""{"scalars":{},"histograms":{}}"""))
    }
    assertTrue(failure.isNonRetryable)
    assertEquals("InvalidProject", failure.type)
    assertNull(fake.lastContextJson, "bridge must not be called for '..' project")
  }

  @Test
  fun leadingDotProjectIsNonRetryableAndBridgeNotCalled() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())

    val failure = assertThrows<ApplicationFailure> {
      backend.push(".hidden", "run", 0L, "aggregate", bundle("""{"scalars":{},"histograms":{}}"""))
    }
    assertTrue(failure.isNonRetryable)
    assertEquals("InvalidProject", failure.type)
    assertNull(fake.lastContextJson, "bridge must not be called for leading-dot project")
  }

  @Test
  fun leadingDashProjectIsNonRetryableAndBridgeNotCalled() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())

    val failure = assertThrows<ApplicationFailure> {
      backend.push("-flag", "run", 0L, "aggregate", bundle("""{"scalars":{},"histograms":{}}"""))
    }
    assertTrue(failure.isNonRetryable)
    assertEquals("InvalidProject", failure.type)
    assertNull(fake.lastContextJson, "bridge must not be called for leading-dash project")
  }

  @Test
  fun overlongProjectIsNonRetryableAndBridgeNotCalled() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())

    val failure = assertThrows<ApplicationFailure> {
      backend.push("a".repeat(200), "run", 0L, "aggregate", bundle("""{"scalars":{},"histograms":{}}"""))
    }
    assertTrue(failure.isNonRetryable)
    assertEquals("InvalidProject", failure.type)
    assertNull(fake.lastContextJson, "bridge must not be called for over-long project")
  }

  // --- finish: context JSON shape ---

  @Test
  fun finishContextJsonContainsProjectAndRunName() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())
    backend.finish("my-project", "run-1")

    val node = mapper.readTree(fake.lastFinishContextJson)
    assertEquals("my-project", node.get("project").textValue())
    assertEquals("run-1", node.get("run_name").textValue())
  }

  @Test
  fun finishContextJsonBackendFieldIsTrackio() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())
    backend.finish("p", "r")

    val node = mapper.readTree(fake.lastFinishContextJson)
    assertEquals("trackio", node.get("backend").textValue())
  }

  @Test
  fun finishContextJsonHasNoStepField() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())
    backend.finish("p", "r")

    val node = mapper.readTree(fake.lastFinishContextJson)
    assertFalse(node.has("step"), "finish context must not contain step")
  }

  @Test
  fun finishContextJsonHasNoScalarsField() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())
    backend.finish("p", "r")

    val node = mapper.readTree(fake.lastFinishContextJson)
    assertFalse(node.has("scalars"), "finish context must not contain scalars")
  }

  @Test
  fun finishContextJsonHasNoHistogramsField() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())
    backend.finish("p", "r")

    val node = mapper.readTree(fake.lastFinishContextJson)
    assertFalse(node.has("histograms"), "finish context must not contain histograms")
  }

  @Test
  fun finishWithSpaceIdConfigEmitsSpaceIdAndNoServerUrl() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig("owner/myrepo"))
    backend.finish("p", "r")

    val node = mapper.readTree(fake.lastFinishContextJson)
    assertEquals("owner/myrepo", node.get("space_id").textValue())
    assertFalse(node.has("server_url"), "server_url must be absent when spaceId is configured")
  }

  @Test
  fun finishWithServerUrlConfigEmitsServerUrlAndNoSpaceId() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, serverUrlConfig())
    backend.finish("p", "r")

    val node = mapper.readTree(fake.lastFinishContextJson)
    assertEquals("http://trackio.internal/api", node.get("server_url").textValue())
    assertFalse(node.has("space_id"), "space_id must be absent when serverUrl is configured")
  }

  // --- finish: requireSafeProject enforcement ---

  @Test
  fun finishWithSlashInProjectIsNonRetryableAndBridgeNotCalled() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())

    val failure = assertThrows<ApplicationFailure> {
      backend.finish("a/b", "run")
    }
    assertTrue(failure.isNonRetryable)
    assertEquals("InvalidProject", failure.type)
    assertNull(fake.lastFinishContextJson, "bridge must not be called for project with slash")
  }

  @Test
  fun finishWithEmptyProjectIsNonRetryableAndBridgeNotCalled() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())

    val failure = assertThrows<ApplicationFailure> {
      backend.finish("", "run")
    }
    assertTrue(failure.isNonRetryable)
    assertEquals("InvalidProject", failure.type)
    assertNull(fake.lastFinishContextJson, "bridge must not be called for empty project")
  }

  @Test
  fun finishWithLeadingDotProjectIsNonRetryableAndBridgeNotCalled() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())

    val failure = assertThrows<ApplicationFailure> {
      backend.finish(".hidden", "run")
    }
    assertTrue(failure.isNonRetryable)
    assertEquals("InvalidProject", failure.type)
    assertNull(fake.lastFinishContextJson, "bridge must not be called for leading-dot project")
  }

  @Test
  fun finishWithValidProjectCallsBridge() {
    val fake = FakeMeterBridge()
    val backend = TrackioMetricsBackend(fake, spaceIdConfig())
    backend.finish("my-project", "run")

    assertNotNull(fake.lastFinishContextJson, "bridge must be called for valid project")
  }

  // --- finish: bridge failure redacts details ---

  @Test
  fun finishBridgeFailureMessageIsRedacted() {
    val serverUrl = "http://trackio.internal:7899"
    val throwingBridge = ThrowingMeterBridge("connection refused to $serverUrl")
    val config = TrackioBackendConfig(
      spaceId = null,
      serverUrl = serverUrl,
      allowedHosts = setOf("trackio.internal"),
    )
    val backend = TrackioMetricsBackend(throwingBridge, config)

    val ex = assertThrows<RuntimeException> { backend.finish("p", "r") }
    assertEquals("trackio finish failed (details redacted)", ex.message)
  }

  @Test
  fun finishBridgeFailureMessageDoesNotLeakServerUrl() {
    val serverUrl = "http://trackio.internal:7899"
    val throwingBridge = ThrowingMeterBridge("refused $serverUrl details")
    val config = TrackioBackendConfig(
      spaceId = null,
      serverUrl = serverUrl,
      allowedHosts = setOf("trackio.internal"),
    )
    val backend = TrackioMetricsBackend(throwingBridge, config)

    val ex = assertThrows<RuntimeException> { backend.finish("p", "r") }
    assertFalse(ex.message?.contains("trackio.internal") == true, "rethrown message must not contain server host")
  }

  @Test
  fun finishBridgeFailureMessageDoesNotLeakSpaceId() {
    val spaceId = "owner/secret-repo"
    val throwingBridge = ThrowingMeterBridge("failed for $spaceId")
    val config = TrackioBackendConfig(spaceId = spaceId, serverUrl = null, allowedHosts = emptySet())
    val backend = TrackioMetricsBackend(throwingBridge, config)

    val ex = assertThrows<RuntimeException> { backend.finish("p", "r") }
    assertFalse(ex.message?.contains(spaceId) == true, "rethrown message must not contain space_id")
  }

  @Test
  fun finishBridgeFailureIsRetryableNotApplicationFailure() {
    val throwingBridge = ThrowingMeterBridge("transient")
    val config = TrackioBackendConfig(
      spaceId = null,
      serverUrl = "http://trackio.internal:7899",
      allowedHosts = setOf("trackio.internal"),
    )
    val backend = TrackioMetricsBackend(throwingBridge, config)

    val ex = assertThrows<RuntimeException> { backend.finish("p", "r") }
    assertFalse(ex is ApplicationFailure, "scrubbed finish exception must not be ApplicationFailure")
  }

  // --- StdoutMetricsBackend.finish: no-op ---

  @Test
  fun stdoutBackendFinishDoesNotThrow() {
    val backend = StdoutMetricsBackend()
    backend.finish("p", "r")
  }

  // --- Fake bridge ---

  private class FakeMeterBridge : MeterBridge {
    var lastContextJson: String? = null
    var lastFinishContextJson: String? = null
    val called: Boolean get() = lastContextJson != null

    override fun push(contextJson: String) {
      lastContextJson = contextJson
    }

    override fun finish(contextJson: String) {
      lastFinishContextJson = contextJson
    }
  }

  private class ThrowingMeterBridge(private val errorMessage: String) : MeterBridge {
    override fun push(contextJson: String) {
      throw RuntimeException(errorMessage)
    }

    override fun finish(contextJson: String) {
      throw RuntimeException(errorMessage)
    }
  }
}
