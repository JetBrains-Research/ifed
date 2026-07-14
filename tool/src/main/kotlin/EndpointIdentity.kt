package org.jetbrains.ifed.tool

import java.net.URI

/**
 * Endpoint identity normalization, mirrored by the Python `ifed._endpoint`.
 *
 * Two endpoints are the same target when their normal forms are equal: lowercase
 * scheme + host, drop the default port for the scheme, drop a trailing root slash,
 * keep a non-root base path, preserve credentials. `localhost` and `127.0.0.1` are
 * deliberately NOT equated (this is a conflict detector, not a resolver).
 */
object EndpointIdentity {
  private val DEFAULT_PORTS = mapOf("http" to 80, "https" to 443, "ws" to 80, "wss" to 443)

  fun normalize(url: String): String {
    val trimmed = url.trim()
    require(trimmed.isNotEmpty()) { "endpoint must be a non-empty URL" }
    val uri = try {
      URI(trimmed)
    } catch (e: Exception) {
      throw IllegalArgumentException("invalid endpoint URL: $url", e)
    }
    val scheme = uri.scheme?.lowercase()
      ?: throw IllegalArgumentException("endpoint must be an absolute URL with a scheme: $url")
    val host = uri.host?.lowercase()
      ?: throw IllegalArgumentException("endpoint must have a host: $url")

    val userInfo = uri.rawUserInfo?.let { "$it@" } ?: ""

    val port = uri.port
    val hostPort = if (port != -1 && port != DEFAULT_PORTS[scheme]) "$host:$port" else host

    var path = uri.rawPath ?: ""
    path = if (path == "/") "" else path.trimEnd('/')

    return "$scheme://$userInfo$hostPort$path"
  }

  /** True when two endpoints normalize to different targets. */
  fun conflict(a: String, b: String): Boolean = normalize(a) != normalize(b)
}
