/**
 * Inline Values — Federated Kotlin Plan
 * ======================================
 * A simple averaging task with dataset records defined directly in
 * simulation.yaml using the values: field.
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

data class MetricRecord(
  val value: Double,
  val weight: Int
)

fun init(): ServerState {
  return ServerState(average = 0.0, round = 0)
}

fun prepare(serverState: ServerState): Pair<AgentState, InterState> {
  return AgentState(localMean = 0.0) to InterState(round = serverState.round)
}

fun federate(state: AgentState, metric: Sequence<MetricRecord>): AgentState {
  val records = metric.toList()
  if (records.isEmpty()) return AgentState(localMean = 0.0)
  val weightedSum = records.sumOf { it.value * it.weight }
  val totalWeight = records.sumOf { it.weight }
  return AgentState(localMean = weightedSum / totalWeight)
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

  println("agent 1:")
  val data1 = sequenceOf(MetricRecord(10.0, 1), MetricRecord(20.0, 2), MetricRecord(30.0, 3))
    .also { println("  dataset = ${it.toList()}") }
  val data1Again = sequenceOf(MetricRecord(10.0, 1), MetricRecord(20.0, 2), MetricRecord(30.0, 3))
  val agentState1 = federate(agentState, data1Again).also { println("  federate() => $it") }

  println("agent 2:")
  val data2 = sequenceOf(MetricRecord(5.0, 1), MetricRecord(15.0, 1))
    .also { println("  dataset = ${it.toList()}") }
  val data2Again = sequenceOf(MetricRecord(5.0, 1), MetricRecord(15.0, 1))
  val agentState2 = federate(agentState, data2Again).also { println("  federate() => $it") }

  val aggrState = aggregate(sequenceOf(agentState1, agentState2))
    .also { println("aggregate() => $it") }

  val finalState = finalize(aggrState, interState)
  println("finalize() => $finalState")
}
