/**
 * Distributed Counter with `slice` — Federated Kotlin Plan
 * =========================================================
 * A distributed counter that demonstrates the `slice` dataset field. Each
 * agent has 10 records (counts 1..10), but `slice: 3` in task.yaml caps
 * each agent's view to the first 3 records, so federate() sees only [1, 2, 3].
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

data class SelfTestRecord(
  val count: Int
)

fun init(): ServerState {
  return ServerState(totalCount = 0)
}

fun prepare(serverState: ServerState): Pair<AgentState, InterState> {
  return AgentState(runningTotal = 0) to InterState(previousTotal = serverState.totalCount)
}

fun federate(state: AgentState, selfTest: Sequence<SelfTestRecord>): AgentState {
  val localSum = selfTest.sumOf { it.count }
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
  // test() does NOT apply slice — it's a local smoke test of the plan logic.
  // To see the slice in action, run `ifed task run .` (uses task.yaml).
  val serverState = init().also { println("init() => $it") }
  val (agentState, interState) = prepare(serverState).also { println("prepare() => $it") }

  // In production, slice=3 would trim each agent's data to its first 3 records.
  // Here we simulate that manually for clarity.
  val fullDataset = (1..10).map { SelfTestRecord(it) }
  println("full dataset = $fullDataset")
  val sliced = fullDataset.take(3)
  println("sliced (first 3) = $sliced")

  val agentState1 = federate(agentState, sliced.asSequence()).also { println("agent 1 federate() => $it") }
  val agentState2 = federate(agentState, sliced.asSequence()).also { println("agent 2 federate() => $it") }

  val aggrState = aggregate(sequenceOf(agentState1, agentState2))
    .also { println("aggregate() => $it") }
  val finalState = finalize(aggrState, interState)
  println("finalize() => $finalState")
}
