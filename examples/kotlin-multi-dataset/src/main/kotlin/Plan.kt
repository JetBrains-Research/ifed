/**
 * Multi-Dataset — Federated Kotlin Plan
 * ======================================
 * Demonstrates using multiple datasets in a single Kotlin federated task.
 * The federate() function receives multiple Sequence parameters, one per dataset.
 * Uses Iris for feature statistics and Counts for weighting.
 */

data class ServerState(
  val irisAvg: Double,
  val countsSum: Double,
  val round: Int
)

data class AgentState(
  val localIrisAvg: Double,
  val localCountsSum: Double
)

data class InterState(
  val round: Int
)

data class AggrState(
  val avgIris: Double,
  val avgCounts: Double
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
data class CountsRecord(
  val count: Int
)

fun init(): ServerState {
  return ServerState(irisAvg = 0.0, countsSum = 0.0, round = 0)
}

fun prepare(serverState: ServerState): Pair<AgentState, InterState> {
  return AgentState(localIrisAvg = 0.0, localCountsSum = 0.0) to
    InterState(round = serverState.round)
}

// Multiple Sequence parameters — one per dataset.
// Dataset names are inferred from the record class:
//   Sequence<IrisRecord> → dataset "Iris"
//   Sequence<CountsRecord> → dataset "Counts"
fun federate(
  state: AgentState,
  iris: Sequence<IrisRecord>,
  counts: Sequence<CountsRecord>,
): AgentState {
  val irisRecords = iris.toList()
  val irisAvg = if (irisRecords.isNotEmpty())
    irisRecords.sumOf { it.sepal_length + it.petal_length } / irisRecords.size
  else 0.0
  val countsSum = counts.sumOf { it.count }.toDouble()
  return AgentState(
    localIrisAvg = irisAvg,
    localCountsSum = countsSum,
  )
}

fun aggregate(agentStates: Sequence<AgentState>): AggrState {
  val states = agentStates.toList()
  return AggrState(
    avgIris = states.sumOf { it.localIrisAvg } / states.size,
    avgCounts = states.sumOf { it.localCountsSum } / states.size,
  )
}

fun finalize(aggrState: AggrState, interState: InterState): ServerState {
  return ServerState(
    irisAvg = aggrState.avgIris,
    countsSum = aggrState.avgCounts,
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
  val countsData1 = sequenceOf(CountsRecord(10), CountsRecord(20))
  val agentState1 = federate(agentState, irisData1, countsData1)
    .also { println("  federate() => $it") }

  println("agent 2:")
  val irisData2 = sequenceOf(
    IrisRecord(4.9, 3.0, 1.4, 0.2, 0),
    IrisRecord(6.4, 3.2, 4.5, 1.5, 1),
  )
  val countsData2 = sequenceOf(CountsRecord(100), CountsRecord(200), CountsRecord(300))
  val agentState2 = federate(agentState, irisData2, countsData2)
    .also { println("  federate() => $it") }

  val aggrState = aggregate(sequenceOf(agentState1, agentState2))
    .also { println("aggregate() => $it") }

  val finalState = finalize(aggrState, interState)
  println("finalize() => $finalState")
}
