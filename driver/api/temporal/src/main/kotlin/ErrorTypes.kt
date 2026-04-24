package org.jetbrains.ifed.driver.api.temporal

import org.jetbrains.ifed.assigner.api.http.AgentErrorReport
import org.jetbrains.ifed.common.std.NoArg

/**
 * Signal payload delivered by the assigner to [FederatedIterationWorkflow] with a
 * batch of classified agent error reports for this iteration.
 */
@NoArg
data class IterationErrorSignal(
  val entries: List<AgentErrorReport>,
)
