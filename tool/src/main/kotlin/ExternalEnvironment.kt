package org.jetbrains.ifed.tool

import io.ktor.http.HttpStatusCode
import org.jetbrains.ifed.driver.api.http.DriverApi
import org.jetbrains.ifed.driver.api.http.FederatedTaskStatus
import org.jetbrains.ifed.driver.client.DriverClient
import org.jetbrains.ifed.driver.client.DriverClientException
import org.jetbrains.ifed.executor.api.ExecutorApi
import org.jetbrains.ifed.executor.client.ExecutorClient
import org.slf4j.LoggerFactory

class ExternalEnvironment(
  private val driverAddr: String,
  private val executorAddr: String,
  override val wait: Boolean
) : RunEnvironment {
  companion object {
    private val log = LoggerFactory.getLogger(ExternalEnvironment::class.java)
  }

  override val driver: DriverApi = AuthenticatingDriver(DriverClient(driverAddr))
  override val executor: ExecutorApi = AuthenticatingExecutor(ExecutorClient(executorAddr))

  override val name = driverAddr

  override fun start() {
    log.info("External environment connected: driver=$driverAddr executor=$executorAddr")
  }

  override suspend fun findTask(taskId: String): FederatedTaskStatus? = try {
    driver.getTaskStatus(taskId)
  } catch (e: DriverClientException) {
    if (e.status == HttpStatusCode.NotFound) null else throw e
  }

  override fun close() {}
}
