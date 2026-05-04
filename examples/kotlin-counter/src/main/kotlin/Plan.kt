/**
 * Distributed Counter — Federated Kotlin Plan
 * ============================================
 * A simple counter that sums record values across agents using federated
 * aggregation. Demonstrates the basic Kotlin engine workflow.
 */

data class ServerState(
  val totalCount: Int
)

data class AgentState(
  val runningTotal: Int
)

data class InterState(
  val previousTotal: Int
)

data class AggrState(
  val sumOfAgents: Int
)

data class CountsRecord(
  val count: Int
)

fun init(): ServerState {
  return ServerState(totalCount = 0)
}

fun prepare(serverState: ServerState): Pair<AgentState, InterState> {
  return AgentState(runningTotal = 0) to InterState(previousTotal = serverState.totalCount)
}

fun federate(state: AgentState, counts: Sequence<CountsRecord>): AgentState {
  val localSum = counts.sumOf { it.count }
  return AgentState(runningTotal = state.runningTotal + localSum)
}

fun aggregate(agentStates: Sequence<AgentState>): AggrState {
  return AggrState(sumOfAgents = agentStates.sumOf { it.runningTotal })
}

fun finalize(aggrState: AggrState, interState: InterState): ServerState {
  return ServerState(totalCount = interState.previousTotal + aggrState.sumOfAgents)
}

@Suppress("unused")
fun test() {
  val serverState = init().also { println("init() => $it") }

  val (agentState, interState) = prepare(serverState).also { println("prepare() => $it") }

  println("agent 1:")
  val dataset1 = sequenceOf(CountsRecord(5), CountsRecord(3), CountsRecord(7))
    .also { println("  dataset = ${it.toList()}") }
  val agentState1 = federate(agentState, dataset1).also { println("  federate() => $it") }

  println("agent 2:")
  val dataset2 = sequenceOf(CountsRecord(9), CountsRecord(10), CountsRecord(11))
    .also { println("  dataset = ${it.toList()}") }
  val agentState2 = federate(agentState, dataset2).also { println("  federate() => $it") }

  val aggrState = aggregate(sequenceOf(agentState1, agentState2))
    .also { println("aggregate() => $it") }

  val finalState = finalize(aggrState, interState)
  println("finalize() => $finalState")
}
