package org.jetbrains.ifed.tool

import org.jetbrains.ifed.driver.api.http.DriverApi
import org.jetbrains.ifed.driver.client.DriverClient
import org.jetbrains.ifed.executor.api.ExecutorApi
import org.jetbrains.ifed.executor.client.ExecutorClient
import org.slf4j.LoggerFactory

class ExternalEnvironment(
  private val serverAddr: String,
  override val wait: Boolean
) : RunEnvironment {
  companion object {
    private val log = LoggerFactory.getLogger(ExternalEnvironment::class.java)
  }

  override val driver: DriverApi = AuthenticatingDriver(DriverClient(serverAddr))
  override val executor: ExecutorApi = AuthenticatingExecutor(ExecutorClient(serverAddr))

  override val name = serverAddr

  override fun start() {
    log.info("External environment connected: $serverAddr")
  }

  override fun close() {}
}
