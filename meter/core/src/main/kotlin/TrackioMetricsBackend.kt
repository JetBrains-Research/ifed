package org.jetbrains.ifed.meter.core

import com.fasterxml.jackson.databind.node.JsonNodeFactory
import io.temporal.failure.ApplicationFailure
import java.net.URI
import java.nio.file.Path

class TrackioBackendConfig(
  val spaceId: String?,
  val serverUrl: String?,
  val allowedHosts: Set<String>,
) {
  init {
    require((spaceId != null) != (serverUrl != null)) {
      "exactly one of spaceId or serverUrl must be set"
    }
    require(serverUrl == null || allowedHosts.isNotEmpty()) {
      "server_url requires a non-empty allowlist"
    }
  }
}

class TrackioMetricsBackend(
  private val bridge: MeterBridge,
  private val config: TrackioBackendConfig,
) : MetricsBackend {

  override fun push(project: String, runName: String, step: Long, slot: String, bundle: Path) {
    val envelope = ValidatingMetricsParser.parse(bundle)
    requireSafeProject(project)

    val node = JsonNodeFactory.instance.objectNode()
    node.put("project", project)
    node.put("run_name", runName)
    node.put("step", step)
    node.put("slot", slot)
    node.put("backend", "trackio")
    config.serverUrl?.let {
      requireAllowedHost(it)
      node.put("server_url", it)
    }
    config.spaceId?.let {
      requireRepoId(it)
      node.put("space_id", it)
    }

    val scalars = node.putObject("scalars")
    envelope.scalars.forEach { (k, v) -> scalars.put(k, v) }

    val histograms = node.putObject("histograms")
    envelope.histograms.forEach { (k, counts) ->
      val arr = histograms.putArray(k)
      counts.forEach { arr.add(it) }
    }

    if (envelope.histogramEdges.isNotEmpty()) {
      val edges = node.putObject("histogram_edges")
      envelope.histogramEdges.forEach { (k, e) ->
        val arr = edges.putArray(k)
        e.forEach { arr.add(it) }
      }
    }

    try {
      bridge.push(node.toString())
    } catch (e: Exception) {
      // The native traceback can echo server_url/space_id; drop it entirely (stays retryable — outages are transient).
      throw RuntimeException("trackio push failed (details redacted)")
    }
  }

  override fun finish(project: String, runName: String) {
    requireSafeProject(project)

    val node = JsonNodeFactory.instance.objectNode()
    node.put("project", project)
    node.put("run_name", runName)
    node.put("backend", "trackio")
    config.serverUrl?.let {
      requireAllowedHost(it)
      node.put("server_url", it)
    }
    config.spaceId?.let {
      requireRepoId(it)
      node.put("space_id", it)
    }

    try {
      bridge.finish(node.toString())
    } catch (e: Exception) {
      throw RuntimeException("trackio finish failed (details redacted)")
    }
  }

  private fun requireSafeProject(project: String) {
    if (!SAFE_PROJECT.matches(project)) {
      throw ApplicationFailure.newNonRetryableFailure(
        "project is not a well-formed slug", "InvalidProject"
      )
    }
  }

  private fun requireAllowedHost(serverUrl: String) {
    val uri = try {
      URI(serverUrl)
    } catch (e: Exception) {
      throw ApplicationFailure.newNonRetryableFailure("malformed server_url", "InvalidServerUrl")
    }
    // Reject non-web schemes (file/gopher/etc.) that could reach unintended resources.
    if (uri.scheme?.lowercase() !in ALLOWED_SCHEMES) {
      throw ApplicationFailure.newNonRetryableFailure("server_url scheme not allowed", "InvalidServerUrl")
    }
    val host = uri.host
    if (host == null || host !in config.allowedHosts) {
      throw ApplicationFailure.newNonRetryableFailure(
        "server_url host not in allow-list", "ServerUrlNotAllowed"
      )
    }
  }

  private fun requireRepoId(spaceId: String) {
    if (!REPO_ID.matches(spaceId)) {
      throw ApplicationFailure.newNonRetryableFailure(
        "space_id is not a well-formed HF repo id", "InvalidSpaceId"
      )
    }
  }

  private companion object {
    val REPO_ID = Regex("^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+$")
    val SAFE_PROJECT = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
    val ALLOWED_SCHEMES = setOf("http", "https")
  }
}
