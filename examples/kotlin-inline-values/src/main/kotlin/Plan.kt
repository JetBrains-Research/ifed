/**
 * Inline Values — Federated Kotlin Plan
 * ======================================
 * A simple averaging task with SelfTest dataset records defined directly in
 * simulation.yaml using the values: field. Different values per agent
 * demonstrate asymmetric data distribution.
 */

data class ServerState(
  val average: Double,
  val round: Int
)

data class AgentState(
  val localMean: Double
)

data class InterState(
  val round: Int
)

data class AggrState(
  val combinedMean: Double
)

data class SelfTestRecord(
  val count: Int
)

fun init(): ServerState {
  return ServerState(average = 0.0, round = 0)
}

fun prepare(serverState: ServerState): Pair<AgentState, InterState> {
  return AgentState(localMean = 0.0) to InterState(round = serverState.round)
}

@Suppress("UNUSED_PARAMETER")
fun federate(state: AgentState, selfTest: Sequence<SelfTestRecord>): AgentState {
  val records = selfTest.toList()
  if (records.isEmpty()) return AgentState(localMean = 0.0)
  val sum = records.sumOf { it.count }.toDouble()
  return AgentState(localMean = sum / records.size)
}

fun aggregate(agentStates: Sequence<AgentState>): AggrState {
  val states = agentStates.toList()
  return AggrState(combinedMean = states.sumOf { it.localMean } / states.size)
}

fun finalize(aggrState: AggrState, interState: InterState): ServerState {
  return ServerState(
    average = aggrState.combinedMean,
    round = interState.round + 1,
  )
}

@Suppress("unused")
fun test() {
  val serverState = init().also { println("init() => $it") }
  val (agentState, interState) = prepare(serverState).also { println("prepare() => $it") }

  println("agent 1 (small counts):")
  val data1 = sequenceOf(SelfTestRecord(1), SelfTestRecord(2), SelfTestRecord(3))
  val agentState1 = federate(agentState, data1).also { println("  federate() => $it") }

  println("agent 2 (large counts):")
  val data2 = sequenceOf(SelfTestRecord(100), SelfTestRecord(200))
  val agentState2 = federate(agentState, data2).also { println("  federate() => $it") }

  val aggrState = aggregate(sequenceOf(agentState1, agentState2))
    .also { println("aggregate() => $it") }

  val finalState = finalize(aggrState, interState)
  println("finalize() => $finalState")
}
