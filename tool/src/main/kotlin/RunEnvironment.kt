package org.jetbrains.ifed.tool

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.driver.api.http.DriverApi
import org.jetbrains.ifed.driver.api.http.FederatedTaskStatus
import org.jetbrains.ifed.executor.api.ExecutorApi

data class UploadedArtifacts(
  val serverPlanRef: ArtifactReference,
  val agentPlanRef: ArtifactReference,
  val stateRef: ArtifactReference?,
)

interface RunEnvironment : AutoCloseable {
  val driver: DriverApi
  val executor: ExecutorApi
  val name: String
  val wait: Boolean

  fun start()

  // null when no task with this id exists.
  suspend fun findTask(taskId: String): FederatedTaskStatus?
}
