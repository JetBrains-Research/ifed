data class ServerState(
  val totalCount: Int
)

data class AgentState(
  val localCount: Int
)

data class InterState(
  val interCount: Int
)

data class AggrState(
  val aggCount: Int
)

data class DataRecord(
  val count: Int
)

fun init(): ServerState {
  return ServerState(0)
}

fun prepare(serverState: ServerState): Pair<AgentState, InterState> {
  return AgentState(serverState.totalCount / 2) to InterState(serverState.totalCount)
}

fun federate(state: AgentState, selfTest: Sequence<DataRecord>): AgentState {
  return AgentState(state.localCount + selfTest.sumOf { it.count })
}

fun aggregate(agentStates: Sequence<AgentState>): AggrState {
  return AggrState(agentStates.sumOf { it.localCount })
}

fun finalize(aggrState: AggrState, interState: InterState): ServerState {
  return ServerState(aggrState.aggCount + interState.interCount)
}

// Builder functions (optional) — transform or generate datasets
// Reference by name in task.yaml: `builder: transformRecord`
//
// data class TransformedRecord(val feature: Double, val label: Int)
//
// @Suppress("unused")
// fun transform(record: DataRecord) = TransformedRecord(
//   feature = record.count * 2.0,
//   label = record.count
// )
//
// data class SyntheticRecord(val x: Float)
//
// @Suppress("unused")
// fun generate() = SyntheticRecord(x = kotlin.random.Random.nextFloat())

// Optional functionality
@Suppress("unused")
fun test() {
  val serverState = init().also { println("init() => $it") }
  val (agentState, interState) = prepare(serverState).also { println("prepare() => $it") }
  println("agent 1:")
  val dataset1 = sequenceOf(DataRecord(1), DataRecord(2)).also { println(" dataset = ${it.toList()}") }
  val agentState1 = federate(agentState, dataset1).also { println(" federate() => $it") }
  println("agent 2:")
  val dataset2 = sequenceOf(DataRecord(10), DataRecord(20)).also { println(" dataset = ${it.toList()}") }
  val agentState2 = federate(agentState, dataset2).also { println(" federate() => $it") }
  val aggrState = aggregate(sequenceOf(agentState1, agentState2)).also { println("aggregate() => $it") }
  val finalState = finalize(aggrState, interState)
  println("finalize() => $finalState")
}
