package org.jetbrains.ifed.tool

import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.driver.client.DriverClient
import org.slf4j.LoggerFactory

class ExternalEnvironment(
  private val driverAddr: String,
  override val wait: Boolean
) : RunEnvironment {
  companion object {
    private val log = LoggerFactory.getLogger(ExternalEnvironment::class.java)
  }

  override val driver = DriverClient(driverAddr)

  override lateinit var storageConfig: ArtifactStorageSpec

  override fun start() {
    runBlocking {
      storageConfig = driver.getStorageConfig()
      log.info("External environment connected: $driverAddr")
    }
  }

  override fun close() {}
}
