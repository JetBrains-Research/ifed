package org.jetbrains.ifed.assigner.api.http

import org.jetbrains.ifed.driver.api.http.Version
import java.time.Duration

data class JobRequest(
  val population: String,
  val version: Version,
)

data class Job(
  val tasks: List<AgentTask>,
  val delay: Duration,
)

data class JobTaskResult(
  val agentId: String,
  val iterationId: String,
  val checksum: String,
)

interface ProtocolV2 {
  suspend fun getJob(request: JobRequest): Job
  suspend fun submit(result: JobTaskResult)
}
