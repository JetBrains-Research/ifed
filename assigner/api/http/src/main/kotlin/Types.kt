package org.jetbrains.ifed.assigner.api.http

import java.time.Duration

data class AgentSessionContext(
  val eligibleTasks: List<AgentTask>,
  val startToAssignTimeout: Duration,
  val assignToSubmitTimeout: Duration,
) {
  constructor() : this(
    eligibleTasks = emptyList(),
    startToAssignTimeout = Duration.ofMinutes(1),
    assignToSubmitTimeout = Duration.ofMinutes(1),
  )
}

data class AgentAssignment(
  val taskIds: List<String>,
) {
  @Suppress("UNUSED_PARAMETER") // for Temporal serialization
  constructor() : this(taskIds = emptyList())
}

data class AgentSessionTaskSelector(
  val taskIds: List<String>,
) {
  @Suppress("UNUSED_PARAMETER") // for Temporal serialization
  constructor() : this(taskIds = emptyList())
}

data class AgentTasks(
  val tasks: List<AgentTask>,
) {
  @Suppress("UNUSED_PARAMETER") // for Temporal serialization
  constructor() : this(tasks = emptyList())
}

data class TaskSubmission(
  val taskId: String,
) {
  constructor() : this(taskId = "")
}

data class AgentSessionResult(
  val submissions: List<TaskSubmission>,
) {
  constructor() : this(submissions = emptyList())
}
