data class ServerState(
  val value: Int
)

data class AgentState(
  val value: Int
)

data class Features(
  val num: Int,
)

fun init(): ServerState = ServerState(0)
fun prepare(state: ServerState) = Pair(state, AgentState(0))
fun federate(state: AgentState, data: Sequence<Features>): AgentState {
  val res = AgentState(
    value = state.value + data.sumOf { it.num ?: 1 }
  )

  println("STATE: $state")
  println("DATA: ${data.toList()}")
  println("MYRES: $res")
  return res
}

fun aggregate(states: Sequence<AgentState>): AgentState = AgentState(
  value = states.sumOf { it.value }
)

fun finalize(server: ServerState, aggregated: AgentState) = ServerState(
  value = server.value + aggregated.value
)
