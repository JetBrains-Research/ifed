package org.jetbrains.ifed.tool

import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.driver.api.http.DriverApi

interface RunEnvironment : AutoCloseable {
  val driver: DriverApi
  val storageConfig: ArtifactStorageSpec
  val wait: Boolean

  fun start()
}
