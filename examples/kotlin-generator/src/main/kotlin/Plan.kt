/**
 * Dataset Generator — Federated Kotlin Plan
 * ==========================================
 * Demonstrates generator virtual datasets in Kotlin: agents produce synthetic
 * data on-the-fly without needing any physical dataset.
 */

data class ServerState(
  val totalGenerated: Int,
  val round: Int
)

data class AgentState(
  val count: Int
)

data class InterState(
  val round: Int
)

data class AggrState(
  val totalCount: Int
)

// Generator dataset — produces synthetic records from scratch
data class SyntheticRecord(
  val x: Float,
  val label: Int
) {
  companion object {
    var counter = 0

    fun make(): SyntheticRecord? {
      if (counter >= 20) return null  // stop after 20 records
      counter++
      val x = kotlin.random.Random.nextFloat()
      val label = if (x > 0.5f) 1 else 0
      return SyntheticRecord(x = x, label = label)
    }
  }
}

fun init(): ServerState {
  return ServerState(totalGenerated = 0, round = 0)
}

fun prepare(serverState: ServerState): Pair<AgentState, InterState> {
  return AgentState(count = 0) to InterState(round = serverState.round)
}

// IFED discovers make() with 0 parameters → generator.
// It calls make() repeatedly until null is returned, then passes
// the generated Sequence<SyntheticRecord> to federate().
fun federate(state: AgentState, synthetic: Sequence<SyntheticRecord>): AgentState {
  val records = synthetic.toList()
  val positives = records.count { it.label == 1 }
  println("  generated ${records.size} records, $positives positive")
  return AgentState(count = state.count + records.size)
}

fun aggregate(agentStates: Sequence<AgentState>): AggrState {
  return AggrState(totalCount = agentStates.sumOf { it.count })
}

fun finalize(aggrState: AggrState, interState: InterState): ServerState {
  return ServerState(
    totalGenerated = aggrState.totalCount,
    round = interState.round + 1,
  )
}

@Suppress("unused")
fun test() {
  val serverState = init().also { println("init() => $it") }
  val (agentState, interState) = prepare(serverState).also { println("prepare() => $it") }

  println("agent 1:")
  SyntheticRecord.counter = 0
  val generated1 = generateSequence { SyntheticRecord.make() }
  val agentState1 = federate(agentState, generated1).also { println("  federate() => $it") }

  println("agent 2:")
  SyntheticRecord.counter = 0
  val generated2 = generateSequence { SyntheticRecord.make() }
  val agentState2 = federate(agentState, generated2).also { println("  federate() => $it") }

  val aggrState = aggregate(sequenceOf(agentState1, agentState2))
    .also { println("aggregate() => $it") }

  val finalState = finalize(aggrState, interState)
  println("finalize() => $finalState")
}
