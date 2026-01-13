package org.jetbrains.ifed.tool

import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.driver.api.http.StorageConfig
import org.jetbrains.ifed.driver.client.DriverClient
import org.slf4j.LoggerFactory

class ExternalEnvironment(
  driverAddr: String,
  override val wait: Boolean
) : RunEnvironment {
  companion object {
    private val log = LoggerFactory.getLogger(ExternalEnvironment::class.java)
  }

  override val driver = DriverClient(driverAddr)

  override lateinit var storageConfig: StorageConfig

  override fun start() {
    runBlocking {
      storageConfig = driver.getStorageConfig()
      log.info("External environment initialized with storage: ${storageConfig.external}")
    }
  }

  override fun close() {}
}
