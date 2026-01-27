package org.jetbrains.ifed.tool

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.driver.api.http.DriverApi

data class UploadedArtifacts(
  val planRef: ArtifactReference,
  val stateRef: ArtifactReference?,
)

interface RunEnvironment : AutoCloseable {
  val driver: DriverApi
  val storageConfig: ArtifactStorageSpec
  val wait: Boolean

  fun start()
}
