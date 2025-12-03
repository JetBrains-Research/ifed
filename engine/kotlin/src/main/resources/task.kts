import kotlinx.serialization.Serializable

@Serializable
data class ServerState(
  val value: Int
)

@Serializable
data class AgentState(
  val value: Int
)

fun prepare(state: ServerState) = Pair(state, AgentState(0))
fun federate(state: AgentState, data1: Sequence<Int>, data2: Sequence<Int>) = AgentState(
  value = state.value + data1.sum() + data2.sum()
)

fun aggregate(states: Sequence<AgentState>): AgentState = AgentState(
  value = states.sumOf { it.value }
)

fun finalize(server: ServerState, aggregated: AgentState) = ServerState(
  value = server.value + aggregated.value
)
