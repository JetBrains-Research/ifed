data class ServerState(
  val value: Int
)

data class AgentState(
  val value: Int
)

data class Features(
  val num: Int,
  val str: String,
  val bool2: Boolean
)

fun prepare(state: ServerState) = Pair(state, AgentState(0))
fun federate(state: AgentState, data: Sequence<Features>) = AgentState(
  value = state.value + data.sumOf { it.num }
)

fun aggregate(states: Sequence<AgentState>): AgentState = AgentState(
  value = states.sumOf { it.value }
)

fun finalize(server: ServerState, aggregated: AgentState) = ServerState(
  value = server.value + aggregated.value
)
