/**
 * Multi-Dataset — Federated Kotlin Plan
 * ======================================
 * Demonstrates using multiple datasets in a single Kotlin federated task.
 * The federate() function receives multiple Sequence parameters, one per dataset.
 */

data class ServerState(
  val trainingScore: Double,
  val validationScore: Double,
  val round: Int
)

data class AgentState(
  val trainSum: Double,
  val validSum: Double
)

data class InterState(
  val round: Int
)

data class AggrState(
  val avgTrainSum: Double,
  val avgValidSum: Double
)

// First dataset — training data
data class TrainRecord(
  val value: Int
)

// Second dataset — validation data
data class ValidRecord(
  val score: Double
)

fun init(): ServerState {
  return ServerState(trainingScore = 0.0, validationScore = 0.0, round = 0)
}

fun prepare(serverState: ServerState): Pair<AgentState, InterState> {
  return AgentState(trainSum = 0.0, validSum = 0.0) to
    InterState(round = serverState.round)
}

// Multiple Sequence parameters — one per dataset.
// Dataset names are inferred from the record class:
//   Sequence<TrainRecord> → dataset "Train"
//   Sequence<ValidRecord> → dataset "Valid"
fun federate(
  state: AgentState,
  train: Sequence<TrainRecord>,
  valid: Sequence<ValidRecord>,
): AgentState {
  val trainSum = train.sumOf { it.value.toDouble() }
  val validSum = valid.sumOf { it.score }
  return AgentState(
    trainSum = state.trainSum + trainSum,
    validSum = state.validSum + validSum,
  )
}

fun aggregate(agentStates: Sequence<AgentState>): AggrState {
  val states = agentStates.toList()
  return AggrState(
    avgTrainSum = states.sumOf { it.trainSum } / states.size,
    avgValidSum = states.sumOf { it.validSum } / states.size,
  )
}

fun finalize(aggrState: AggrState, interState: InterState): ServerState {
  return ServerState(
    trainingScore = aggrState.avgTrainSum,
    validationScore = aggrState.avgValidSum,
    round = interState.round + 1,
  )
}

@Suppress("unused")
fun test() {
  val serverState = init().also { println("init() => $it") }
  val (agentState, interState) = prepare(serverState).also { println("prepare() => $it") }

  println("agent 1:")
  val trainData1 = sequenceOf(TrainRecord(10), TrainRecord(20), TrainRecord(30))
  val validData1 = sequenceOf(ValidRecord(0.8), ValidRecord(0.9))
  val agentState1 = federate(agentState, trainData1, validData1)
    .also { println("  federate() => $it") }

  println("agent 2:")
  val trainData2 = sequenceOf(TrainRecord(100), TrainRecord(200))
  val validData2 = sequenceOf(ValidRecord(0.7), ValidRecord(0.6), ValidRecord(0.85))
  val agentState2 = federate(agentState, trainData2, validData2)
    .also { println("  federate() => $it") }

  val aggrState = aggregate(sequenceOf(agentState1, agentState2))
    .also { println("aggregate() => $it") }

  val finalState = finalize(aggrState, interState)
  println("finalize() => $finalState")
}
