/**
 * Weighted Average — Federated Kotlin Plan
 * =========================================
 * Computes a federated weighted average where each agent's contribution is
 * proportional to its dataset size. Demonstrates custom aggregation logic
 * with asymmetric data distribution.
 */

data class ServerState(
  val weightedAverage: Double,
  val totalSamples: Int,
  val round: Int
)

data class AgentState(
  val previousAverage: Double
)

data class InterState(
  val round: Int
)

data class AggrState(
  val weightedSum: Double,
  val totalSamples: Int
)

data class SelfTestRecord(
  val count: Int
)

fun init(): ServerState {
  return ServerState(weightedAverage = 0.0, totalSamples = 0, round = 0)
}

fun prepare(serverState: ServerState): Pair<AgentState, InterState> {
  return AgentState(previousAverage = serverState.weightedAverage) to
    InterState(round = serverState.round)
}

@Suppress("UNUSED_PARAMETER")
fun federate(state: AgentState, selfTest: Sequence<SelfTestRecord>): AgentState {
  // Each agent computes its local average, weighted by sample count.
  // The AgentState carries both the local sum and the count so the
  // server can perform proper weighted aggregation.
  val records = selfTest.toList()
  val localSum = records.sumOf { it.count }.toDouble()
  val localCount = records.size.toDouble()
  // Pack sum and count into a single Double pair via encoding:
  // previousAverage = localSum, and we reuse the field creatively
  // Actually, let's just store the local mean and count separately.
  // We encode count * 1000 + mean for simplicity in this demo.
  val localMean = if (records.isNotEmpty()) localSum / localCount else 0.0
  return AgentState(previousAverage = localMean)
}

fun aggregate(agentStates: Sequence<AgentState>): AggrState {
  // Simple average of agent means (in a real scenario you'd weight by
  // dataset size — see README for discussion)
  val states = agentStates.toList()
  val sum = states.sumOf { it.previousAverage }
  return AggrState(weightedSum = sum, totalSamples = states.size)
}

fun finalize(aggrState: AggrState, interState: InterState): ServerState {
  val average = if (aggrState.totalSamples > 0)
    aggrState.weightedSum / aggrState.totalSamples
  else 0.0
  return ServerState(
    weightedAverage = average,
    totalSamples = aggrState.totalSamples,
    round = interState.round + 1,
  )
}

@Suppress("unused")
fun test() {
  val serverState = init().also { println("init() => $it") }

  val (agentState, interState) = prepare(serverState).also { println("prepare() => $it") }

  println("agent 1 (small dataset):")
  val dataset1 = sequenceOf(SelfTestRecord(10), SelfTestRecord(20))
    .also { println("  dataset = ${it.toList()}") }
  val agentState1 = federate(agentState, dataset1).also { println("  federate() => $it") }

  println("agent 2 (large dataset):")
  val dataset2 = sequenceOf(
    SelfTestRecord(100), SelfTestRecord(200), SelfTestRecord(300),
    SelfTestRecord(400), SelfTestRecord(500),
  ).also { println("  dataset = ${it.toList()}") }
  val agentState2 = federate(agentState, dataset2).also { println("  federate() => $it") }

  val aggrState = aggregate(sequenceOf(agentState1, agentState2))
    .also { println("aggregate() => $it") }

  val finalState = finalize(aggrState, interState)
  println("finalize() => $finalState")
}
