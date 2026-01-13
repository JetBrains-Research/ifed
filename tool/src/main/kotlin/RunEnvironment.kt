package org.jetbrains.ifed.tool

import org.jetbrains.ifed.driver.api.http.DriverApi
import org.jetbrains.ifed.driver.api.http.StorageConfig

interface RunEnvironment : AutoCloseable {
  val driver: DriverApi
  val storageConfig: StorageConfig
  val wait: Boolean

  fun start()
}
