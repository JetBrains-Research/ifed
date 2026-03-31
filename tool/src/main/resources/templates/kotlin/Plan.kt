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

data class SelfTestRecord(
  val count: Int
)

fun init(): ServerState {
  return ServerState(0)
}

fun prepare(serverState: ServerState): Pair<AgentState, InterState> {
  return AgentState(serverState.totalCount / 2) to InterState(serverState.totalCount)
}

fun federate(state: AgentState, selfTest: Sequence<SelfTestRecord>): AgentState {
  return AgentState(state.localCount + selfTest.sumOf { it.count })
}

fun aggregate(agentStates: Sequence<AgentState>): AggrState {
  return AggrState(agentStates.sumOf { it.localCount })
}

fun finalize(aggrState: AggrState, interState: InterState): ServerState {
  return ServerState(aggrState.aggCount + interState.interCount)
}

// Virtual datasets (optional) — use companion object make().
// Return null to filter (transformer) or stop (generator).
// Use companion state for counters.
//
// Transformer (takes a base record):
//data class TransformedRecord(val feature: Double, val label: Int) {
//  companion object {
//    var accepted = 0
//    fun make(record: SelfTestRecord): TransformedRecord? {
//      if (record.count < 0) return null  // filter
//      accepted++
//      return TransformedRecord(feature = record.count * 2.0, label = record.count)
//    }
//  }
//}
//
// Generator (no base record):
//data class SyntheticRecord(val x: Float) {
//  companion object {
//    var counter = 0
//    fun make(): SyntheticRecord? {
//      if (counter >= 100) return null  // stop
//      counter++
//      return SyntheticRecord(x = kotlin.random.Random.nextFloat())
//    }
//  }
//}

// Optional functionality
@Suppress("unused")
fun test() {
  val serverState = init().also { println("init() => $it") }
  val (agentState, interState) = prepare(serverState).also { println("prepare() => $it") }
  println("agent 1:")
  val dataset1 = sequenceOf(SelfTestRecord(1), SelfTestRecord(2)).also { println(" dataset = ${it.toList()}") }
  val agentState1 = federate(agentState, dataset1).also { println(" federate() => $it") }
  println("agent 2:")
  val dataset2 = sequenceOf(SelfTestRecord(10), SelfTestRecord(20)).also { println(" dataset = ${it.toList()}") }
  val agentState2 = federate(agentState, dataset2).also { println(" federate() => $it") }
  val aggrState = aggregate(sequenceOf(agentState1, agentState2)).also { println("aggregate() => $it") }
  val finalState = finalize(aggrState, interState)
  println("finalize() => $finalState")
}
