package org.jetbrains.ifed.assigner.api.http

import org.jetbrains.ifed.common.std.NoArg
import java.time.Duration

@NoArg
data class AgentSessionContext(
  val eligibleTasks: List<AgentTask>,
  val startToAssignTimeout: Duration,
  val assignToSubmitTimeout: Duration,
)

@NoArg
data class AgentAssignmentFcp(
  val taskIds: List<String>,
)

@NoArg
data class AgentSessionTaskSelector(
  val taskIds: List<String>,
)

@NoArg
data class AgentTasks(
  val tasks: List<AgentTask>,
)

@NoArg
data class TaskSubmission(
  val taskId: String,
)

@NoArg
data class AgentSessionResult(
  val submissions: List<TaskSubmission>,
)
