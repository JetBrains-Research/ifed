/**
 * Dataset Transformer — Federated Kotlin Plan
 * ============================================
 * Demonstrates virtual dataset transformers: a companion object make() method
 * that transforms raw SelfTest records into a derived dataset, with filtering
 * and persistent state.
 */

data class ServerState(
  val totalScore: Double,
  val round: Int
)

data class AgentState(
  val localScore: Double
)

data class InterState(
  val round: Int
)

data class AggrState(
  val combinedScore: Double
)

// Base dataset — loaded from simulation data
data class SelfTestRecord(
  val count: Int
)

// Transformed dataset — built from SelfTestRecord via make()
data class ScaledRecord(
  val value: Double,
  val weight: Int
) {
  companion object {
    // State persists across make() calls within a single federate() invocation
    var accepted = 0

    fun make(record: SelfTestRecord): ScaledRecord? {
      // Filter out records with count <= 0
      if (record.count <= 0) return null

      accepted++
      return ScaledRecord(
        value = record.count * 2.5,
        weight = accepted,
      )
    }
  }
}

fun init(): ServerState {
  return ServerState(totalScore = 0.0, round = 0)
}

fun prepare(serverState: ServerState): Pair<AgentState, InterState> {
  return AgentState(localScore = 0.0) to InterState(round = serverState.round)
}

// The federate() function takes Sequence<ScaledRecord> — the transformed dataset.
// IFED automatically discovers the transformer via ScaledRecord.Companion.make()
// and applies it to the SelfTest base dataset.
fun federate(state: AgentState, scaled: Sequence<ScaledRecord>): AgentState {
  val weightedSum = scaled.sumOf { it.value * it.weight }
  return AgentState(localScore = state.localScore + weightedSum)
}

fun aggregate(agentStates: Sequence<AgentState>): AggrState {
  return AggrState(combinedScore = agentStates.sumOf { it.localScore })
}

fun finalize(aggrState: AggrState, interState: InterState): ServerState {
  return ServerState(
    totalScore = aggrState.combinedScore,
    round = interState.round + 1,
  )
}

@Suppress("unused")
fun test() {
  val serverState = init().also { println("init() => $it") }
  val (agentState, interState) = prepare(serverState).also { println("prepare() => $it") }

  println("agent 1:")
  // Simulate raw SelfTest records — some will be filtered
  val rawData = sequenceOf(
    SelfTestRecord(5), SelfTestRecord(-1), SelfTestRecord(3), SelfTestRecord(0), SelfTestRecord(7)
  )
  // In production, IFED applies the transformer automatically.
  // Here we simulate it manually.
  ScaledRecord.accepted = 0
  val transformed = rawData.mapNotNull { ScaledRecord.make(it) }
    .also { println("  raw=5 -> transformed=${it.toList().size} (filtered negatives/zeros)") }
  ScaledRecord.accepted = 0
  val transformedList = rawData.mapNotNull { ScaledRecord.make(it) }
  val agentState1 = federate(agentState, transformedList).also { println("  federate() => $it") }

  println("agent 2:")
  ScaledRecord.accepted = 0
  val rawData2 = sequenceOf(SelfTestRecord(10), SelfTestRecord(20))
  val transformed2 = rawData2.mapNotNull { ScaledRecord.make(it) }
  val agentState2 = federate(agentState, transformed2).also { println("  federate() => $it") }

  val aggrState = aggregate(sequenceOf(agentState1, agentState2))
    .also { println("aggregate() => $it") }

  val finalState = finalize(aggrState, interState)
  println("finalize() => $finalState")
}
