package org.jetbrains.ifed.agent.core

import org.jetbrains.ifed.assigner.client.AssignerClient

data class AgentContext(
  val population: String,
  //val version: Version,
)

class AgentLoop(
  private val assigner: AssignerClient,
  private val ctx: AgentContext,
) {
  suspend fun run() {
    while (true) {
      /*assigner.assign(
        AgentRequest(
          population = "test/pop",
          version = Version(1, 0, 0),
        )
      )*/
    }
  }
}
