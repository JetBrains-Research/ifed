/**
 * Multi-Dataset — Federated Kotlin Plan
 * ======================================
 * Demonstrates using multiple datasets in a single Kotlin federated task.
 * The federate() function receives multiple Sequence parameters, one per dataset.
 * Uses Iris for feature statistics and SelfTest for weighting.
 */

data class ServerState(
  val irisAvg: Double,
  val selfTestSum: Double,
  val round: Int
)

data class AgentState(
  val localIrisAvg: Double,
  val localSelfTestSum: Double
)

data class InterState(
  val round: Int
)

data class AggrState(
  val avgIris: Double,
  val avgSelfTest: Double
)

// First dataset — Iris flower measurements
// Field names must match the dataset schema exactly (snake_case)
data class IrisRecord(
  val sepal_length: Double,
  val sepal_width: Double,
  val petal_length: Double,
  val petal_width: Double,
  val species: Int
)

// Second dataset — simple counter
data class SelfTestRecord(
  val count: Int
)

fun init(): ServerState {
  return ServerState(irisAvg = 0.0, selfTestSum = 0.0, round = 0)
}

fun prepare(serverState: ServerState): Pair<AgentState, InterState> {
  return AgentState(localIrisAvg = 0.0, localSelfTestSum = 0.0) to
    InterState(round = serverState.round)
}

// Multiple Sequence parameters — one per dataset.
// Dataset names are inferred from the record class:
//   Sequence<IrisRecord> → dataset "Iris"
//   Sequence<SelfTestRecord> → dataset "SelfTest"
fun federate(
  state: AgentState,
  iris: Sequence<IrisRecord>,
  selfTest: Sequence<SelfTestRecord>,
): AgentState {
  val irisRecords = iris.toList()
  val irisAvg = if (irisRecords.isNotEmpty())
    irisRecords.sumOf { it.sepal_length + it.petal_length } / irisRecords.size
  else 0.0
  val selfTestSum = selfTest.sumOf { it.count }.toDouble()
  return AgentState(
    localIrisAvg = irisAvg,
    localSelfTestSum = selfTestSum,
  )
}

fun aggregate(agentStates: Sequence<AgentState>): AggrState {
  val states = agentStates.toList()
  return AggrState(
    avgIris = states.sumOf { it.localIrisAvg } / states.size,
    avgSelfTest = states.sumOf { it.localSelfTestSum } / states.size,
  )
}

fun finalize(aggrState: AggrState, interState: InterState): ServerState {
  return ServerState(
    irisAvg = aggrState.avgIris,
    selfTestSum = aggrState.avgSelfTest,
    round = interState.round + 1,
  )
}

@Suppress("unused")
fun test() {
  val serverState = init().also { println("init() => $it") }
  val (agentState, interState) = prepare(serverState).also { println("prepare() => $it") }

  println("agent 1:")
  val irisData1 = sequenceOf(
    IrisRecord(5.1, 3.5, 1.4, 0.2, 0),
    IrisRecord(7.0, 3.2, 4.7, 1.4, 1),
    IrisRecord(6.3, 3.3, 6.0, 2.5, 2),
  )
  val selfTestData1 = sequenceOf(SelfTestRecord(10), SelfTestRecord(20))
  val agentState1 = federate(agentState, irisData1, selfTestData1)
    .also { println("  federate() => $it") }

  println("agent 2:")
  val irisData2 = sequenceOf(
    IrisRecord(4.9, 3.0, 1.4, 0.2, 0),
    IrisRecord(6.4, 3.2, 4.5, 1.5, 1),
  )
  val selfTestData2 = sequenceOf(SelfTestRecord(100), SelfTestRecord(200), SelfTestRecord(300))
  val agentState2 = federate(agentState, irisData2, selfTestData2)
    .also { println("  federate() => $it") }

  val aggrState = aggregate(sequenceOf(agentState1, agentState2))
    .also { println("aggregate() => $it") }

  val finalState = finalize(aggrState, interState)
  println("finalize() => $finalState")
}
