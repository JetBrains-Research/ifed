package org.jetbrains.ifed.meter.service

import org.jetbrains.ifed.common.worker.TlsContext
import org.jetbrains.ifed.meter.core.TrackioBackendConfig
import org.slf4j.LoggerFactory
import java.nio.file.Path

class MeterContext(
  val temporalEndpoint: String,
  val tmpDir: Path,
  val port: Int = 0,
  val tls: TlsContext = TlsContext(),
  val trackioConfig: TrackioBackendConfig? = null,
  val venvDir: String? = null,
) {
  init {
    LoggerFactory.getLogger(MeterContext::class.java).info("Initializing...")
  }

  companion object {
    fun trackioConfigFromEnv(env: (String) -> String? = System::getenv): TrackioBackendConfig? {
      val spaceId = env("TRACKIO_SPACE_ID")
      val serverUrl = env("TRACKIO_SERVER_URL")
      if (spaceId == null && serverUrl == null) return null
      val allowedHosts = env("TRACKIO_ALLOWED_HOSTS")
        ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
        ?: emptySet()
      return TrackioBackendConfig(spaceId = spaceId, serverUrl = serverUrl, allowedHosts = allowedHosts)
    }
  }
}
