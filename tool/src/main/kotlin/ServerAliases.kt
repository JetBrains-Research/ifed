package org.jetbrains.ifed.tool

import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec

data class ServerTarget(
  val driver: String,
  val executor: String,
  val assigner: String,
  val storage: ArtifactStorageSpec? = null,
) {
  companion object {
    fun uniform(url: String, storage: ArtifactStorageSpec? = null) =
      ServerTarget(url, url, url, storage)
  }
}

private fun dev(base: Int, storagePort: Int) = ServerTarget(
  driver = "http://localhost:${base + 4}",
  executor = "http://localhost:${base + 6}",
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

private val REMOTE_ALIASES: Map<String, ServerTarget> = mapOf(
  "stgn" to ServerTarget.uniform("https://stgn.ifed.jbf.app"),
  "prod" to ServerTarget.uniform("https://ifed.jbf.app"),
)

fun isDevMode(): Boolean = System.getenv("IFED_DEV_MODE") == "1"

fun resolveServer(server: String, devMode: Boolean = isDevMode()): ServerTarget {
  REMOTE_ALIASES[server]?.let { return it }
  DEV_ALIASES[server]?.let {
    require(devMode) { "'$server' is a dev-only server alias; set IFED_DEV_MODE=1 to use it" }
    return it
  }
  return ServerTarget.uniform(server)
}

fun serverOptionHelp(devMode: Boolean = isDevMode()): String =
  if (devMode) "IFED server: dev, docker, stgn, prod, or a URL"
  else "IFED server: stgn, prod, or a URL"
