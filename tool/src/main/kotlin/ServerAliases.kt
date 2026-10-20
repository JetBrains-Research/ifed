package org.jetbrains.ifed.tool

import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import java.net.URI
import java.nio.file.Path

data class ServerTarget(
  val driver: String,
  val assigner: String,
  val storage: ArtifactStorageSpec? = null,
) {
  companion object {
    fun uniform(url: String, storage: ArtifactStorageSpec? = null) =
      ServerTarget(url, url, storage)
  }
}

private fun dev(base: Int, storagePort: Int) = ServerTarget(
  driver = "http://localhost:${base + 4}",
  assigner = "http://localhost:${base + 5}",
  storage = ArtifactStorageSpec.Http("http://localhost:$storagePort"),
)

// dev/docker point at a local stack; hidden and rejected unless IFED_DEV_MODE=1.
private val DEV_ALIASES: Map<String, ServerTarget> = mapOf(
  "dev" to dev(55000, 55003),
  "docker" to ServerTarget.uniform(
    "http://localhost:15080",
    ArtifactStorageSpec.Http("http://localhost:15003"),
  ),
)

// Not a ServerTarget: it makes `task run` spawn a local stack instead of talking to one.
const val SIMULATION = "simulation"

fun isDevMode(): Boolean = System.getenv("IFED_DEV_MODE") == "1"

// Unset and set-but-blank both mean "not overridden": exported-then-cleared is a common shell state.
fun envPath(name: String): Path? = System.getenv(name)?.takeIf { it.isNotBlank() }?.let { Path.of(it) }

fun selectedServer(option: String?, configured: String? = System.getenv("IFED_SERVER")): String =
  (option ?: configured?.takeIf { it.isNotBlank() })
    ?.takeIf { it.isNotBlank() }
    ?: throw IllegalArgumentException(
      "No server configured. Pass --server <URL> or set IFED_SERVER; use --server simulation for a local Kotlin run"
    )

fun resolveServer(server: String, devMode: Boolean = isDevMode()): ServerTarget {
  require(server != SIMULATION) {
    "'$SIMULATION' runs a local stack and is only supported by 'ifed task run'"
  }
  DEV_ALIASES[server]?.let {
    require(devMode) { "'$server' is a dev-only server alias; set IFED_DEV_MODE=1 to use it" }
    return it
  }
  require(server.none { it.isWhitespace() || it.isISOControl() } && '?' !in server && '#' !in server) {
    "Invalid server URL; pass an http:// or https:// base URL"
  }
  val url = server.trimEnd('/')
  val uri = URI.create(url)
  require(uri.scheme in setOf("http", "https") && uri.host != null && uri.userInfo == null &&
    (uri.port == -1 || uri.port in 1..65535) && uri.query == null && uri.fragment == null) {
    "Invalid server URL; pass an http:// or https:// base URL"
  }
  return ServerTarget.uniform(url)
}

// Distinguishes a stray server argument from a datastore path, for commands that took the
// server positionally before it became an option.
fun looksLikeServer(value: String): Boolean =
  value in DEV_ALIASES ||
    value.startsWith("http://") || value.startsWith("https://")

fun serverOptionHelp(devMode: Boolean = isDevMode(), simulation: Boolean = false): String {
  val aliases = buildList {
    if (simulation) add(SIMULATION)
    if (devMode) addAll(DEV_ALIASES.keys)
  }
  return if (aliases.isEmpty()) "IFED server URL" else "IFED server: ${aliases.joinToString(", ")}, or a URL"
}
