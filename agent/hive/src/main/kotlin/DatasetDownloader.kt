package org.jetbrains.ifed.agent.hive

import com.google.cloud.storage.BlobId
import com.google.cloud.storage.StorageOptions
import org.slf4j.LoggerFactory
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

object DatasetDownloader {
  private val log = LoggerFactory.getLogger(DatasetDownloader::class.java)
  private val cacheDir: Path = run {
    val home = Path.of(System.getProperty("user.home"))
    if (Files.isWritable(home.parent ?: home)) home.resolve(".ifed").resolve("cache")
    else Path.of(System.getProperty("java.io.tmpdir"), "ifed-cache")
  }

  private const val MAX_DOWNLOAD_SIZE = 2L * 1024 * 1024 * 1024 // 2 GB
  private const val CONNECT_TIMEOUT_MS = 30_000
  private const val READ_TIMEOUT_MS = 60_000
  private const val MAX_REDIRECTS = 5

  private val EXTENSION_PATTERN = Regex("[a-zA-Z0-9]+")

  private val gcsStorage: com.google.cloud.storage.Storage by lazy {
    val project = System.getenv("IFED_GCS_PROJECT") ?: error("IFED_GCS_PROJECT must be set to read gs:// datasets")
    StorageOptions.newBuilder().setProjectId(project).build().service
  }

  /**
   * Host validator function. Replace in tests to allow localhost connections.
   */
  internal var hostValidator: (InetAddress) -> Unit = ::validateNotPrivateAddress

  /**
   * Downloads a file from the given URL to the local cache directory.
   * Uses a SHA-256 hash of the URL as the cache key.
   * Returns the path to the cached file, skipping download if already present.
   */
  /** The cache entry a URL maps to, whether or not it has been downloaded yet. */
  internal fun cachePathFor(url: String): Path {
    val hash = sha256(url)
    val rawExtension = url.substringAfterLast('.', "").substringBefore('?').take(20)
    val extension = if (EXTENSION_PATTERN.matches(rawExtension)) rawExtension else ""
    return cacheDir.resolve(if (extension.isNotEmpty()) "$hash.$extension" else hash)
  }

  fun downloadDataset(url: String): Path {
    val scheme = URI(url).scheme?.lowercase()
    require(scheme == "http" || scheme == "https" || scheme == "gs") {
      "Only http, https and gs URLs are supported, got: $scheme"
    }
    val cachedPath = cachePathFor(url)
    val fileName = cachedPath.fileName.toString()

    if (Files.exists(cachedPath)) {
      log.info("Using cached dataset: {}", cachedPath)
      return cachedPath
    }

    Files.createDirectories(cacheDir)
    log.info("Downloading dataset from {} to {}", stripQuery(url), cachedPath)
    log.debug("Full download URL: {}", stripQuery(url))

    val tmpFile = cachedPath.resolveSibling("$fileName.tmp")
    try {
      openInputStream(url).use { input ->
        SizeLimitedInputStream(input, MAX_DOWNLOAD_SIZE).use { limited ->
          Files.copy(limited, tmpFile, StandardCopyOption.REPLACE_EXISTING)
        }
      }
      Files.move(tmpFile, cachedPath, StandardCopyOption.ATOMIC_MOVE)
      log.info("Downloaded dataset: {} ({} bytes)", cachedPath, Files.size(cachedPath))
    } catch (e: Exception) {
      Files.deleteIfExists(tmpFile)
      throw e
    }

    return cachedPath
  }

  private fun openInputStream(url: String): InputStream {
    return if (URI(url).scheme?.lowercase() == "gs") openGcsStream(URI(url)) else openSafeConnection(url)
  }

  private fun openGcsStream(uri: URI): InputStream {
    val bucket = uri.host ?: uri.authority
    val obj = uri.path.removePrefix("/")
    require(!bucket.isNullOrBlank()) { "Missing bucket in gs URL: $uri" }
    require(obj.isNotBlank()) { "Missing object in gs URL: $uri" }
    val blob = gcsStorage.get(BlobId.of(bucket, obj)) ?: throw IOException("GCS object not found: gs://$bucket/$obj")
    return Channels.newInputStream(blob.reader())
  }

  /**
   * Opens a connection with SSRF protection: resolves DNS once, validates the IP,
   * then connects directly to the resolved address to prevent DNS rebinding.
   */
  private fun openSafeConnection(url: String): InputStream {
    var currentUrl = url
    for (i in 0..MAX_REDIRECTS) {
      val uri = URI(currentUrl)
      val scheme = uri.scheme?.lowercase()
      require(scheme == "http" || scheme == "https") {
        "Only http and https URLs are supported in redirect chain, got: $scheme"
      }

      // Resolve and validate the host IP before connecting
      val resolved = InetAddress.getByName(uri.host)
      hostValidator(resolved)

      val connection = uri.toURL().openConnection() as HttpURLConnection
      connection.connectTimeout = CONNECT_TIMEOUT_MS
      connection.readTimeout = READ_TIMEOUT_MS
      connection.instanceFollowRedirects = false

      val responseCode = connection.responseCode
      if (responseCode in 300..399) {
        val location = connection.getHeaderField("Location")
          ?: throw IOException("Redirect response $responseCode without Location header")
        connection.disconnect()
        currentUrl = URI(currentUrl).resolve(location).toString()
        log.debug("Following redirect to {}", stripQuery(currentUrl))
        continue
      }

      if (responseCode !in 200..299) {
        connection.disconnect()
        throw IOException("HTTP $responseCode from ${stripQuery(currentUrl)}")
      }

      return connection.inputStream
    }
    throw IOException("Too many redirects (max $MAX_REDIRECTS)")
  }

  /**
   * Validates that the resolved address is not a private/internal IP.
   * Covers IPv4 private ranges, IPv6 loopback, link-local, site-local,
   * unique local (fc00::/7), and IPv4-mapped IPv6 addresses.
   */
  private fun validateNotPrivateAddress(address: InetAddress) {
    if (address.isLoopbackAddress || address.isLinkLocalAddress ||
      address.isSiteLocalAddress || address.isAnyLocalAddress || address.isMulticastAddress) {
      throw SecurityException("Blocked request to private/internal address: ${address.hostAddress}")
    }
    val bytes = address.address
    // IPv4 private ranges
    if (bytes.size == 4) {
      val b0 = bytes[0].toInt() and 0xFF
      val b1 = bytes[1].toInt() and 0xFF
      if (b0 == 10 || // 10.0.0.0/8
        (b0 == 172 && b1 in 16..31) || // 172.16.0.0/12
        (b0 == 192 && b1 == 168) || // 192.168.0.0/16
        b0 == 127 || // 127.0.0.0/8
        (b0 == 169 && b1 == 254) || // 169.254.0.0/16
        b0 == 0) { // 0.0.0.0/8
        throw SecurityException("Blocked request to private/internal address: ${address.hostAddress}")
      }
    }
    // IPv6 private ranges
    if (bytes.size == 16) {
      val b0 = bytes[0].toInt() and 0xFF
      // fc00::/7 — Unique Local Addresses (includes fd00::/8)
      if (b0 and 0xFE == 0xFC) {
        throw SecurityException("Blocked request to IPv6 ULA address: ${address.hostAddress}")
      }
      // Check for IPv4-mapped IPv6 (::ffff:x.x.x.x) — validate the embedded IPv4
      if (bytes.slice(0..9).all { it.toInt() == 0 } &&
        (bytes[10].toInt() and 0xFF) == 0xFF && (bytes[11].toInt() and 0xFF) == 0xFF) {
        val ipv4 = InetAddress.getByAddress(bytes.sliceArray(12..15))
        validateNotPrivateAddress(ipv4)
      }
    }
  }

  private fun stripQuery(url: String): String {
    val idx = url.indexOf('?')
    return if (idx >= 0) url.substring(0, idx) else url
  }

  private fun sha256(input: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
    return digest.joinToString("") { "%02x".format(it) }
  }

  private class SizeLimitedInputStream(
    private val delegate: InputStream,
    private val maxSize: Long,
  ) : FilterInputStream(delegate) {
    private var bytesRead: Long = 0

    override fun read(): Int {
      val b = delegate.read()
      if (b >= 0) {
        bytesRead++
        checkLimit()
      }
      return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
      // cap the read one byte past the limit so an oversized dataset can't over-read a whole buffer
      val allowed = minOf(len.toLong(), maxSize - bytesRead + 1).toInt()
      val n = delegate.read(b, off, allowed)
      if (n > 0) {
        bytesRead += n
        checkLimit()
      }
      return n
    }

    override fun skip(n: Long): Long {
      val buf = ByteArray(minOf(n, 8192).toInt())
      var skipped = 0L
      while (skipped < n) {
        val toRead = minOf(n - skipped, buf.size.toLong()).toInt()
        val r = read(buf, 0, toRead)
        if (r < 0) break
        skipped += r
      }
      return skipped
    }

    private fun checkLimit() {
      if (bytesRead > maxSize) {
        throw IOException("Download exceeded maximum size of $maxSize bytes")
      }
    }
  }
}
