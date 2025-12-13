import DataRecord

/*
 * ═══════════════════════════════════════════════════════════════
 *                  Federated Task Dataflow
 * ═══════════════════════════════════════════════════════════════
 *
 *                            init()
 *                               │
 *                               ▼
 *                     ╔═══════════════════╗
 *            ┌───────►║   ServerState     ║
 *            │        ╚═════════╤═════════╝
 *            │                  │
 *            │             prepare()
 *            │                  │
 *            │        ┌─────────┴─────────┐
 *            │        ▼                   ▼
 *            │   ┌──────────┐       ┌──────────┐
 *            │   │AgentState│       │InterState│
 *            │   └─────┬────┘       └─────┬────┘
 *            │         │                  │
 *            │     ┌───┴────┐             │
 *            │     ▼        ▼             │
 *            │ federate() federate()      │
 *            │     │        │             │
 *            │     └───┬────┘             │
 *            │         ▼                  │
 *            │     aggregate()            │
 *            │         │                  │
 *            │         ▼                  │
 *            │   ┌──────────┐             │
 *            │   │AggrState │             │
 *            │   └────┬─────┘             │
 *            │        │                   │
 *            │        └─────────┬─────────┘
 *            │                  ▼
 *            │               finalize()
 *            │                  │
 *            │                  ▼
 *            │       ╔═══════════════════╗
 *            └───────║   ServerState'    ║───┐
 *   (next iteration) ╚═══════════════════╝   │
 *                               │            │
 *                            or done         │
 *                               │            │
 *                               ▼            │
 *                        ╔═══════════╗       │
 *                        ║  Result   ║◄──────┘
 *                        ╚═══════════╝
 *
 * Execution Stages (per iteration):
 *
 *   init()        → Creates initial ServerState if it's not passed explicitly as a file
 *   prepare()     → Splits ServerState → (AgentState, InterState)
 *   federate()    → Executes on each agent with local data → AgentState
 *   aggregate()   → Combines all AgentState results → AggrState
 *   finalize()     → Merges AggrState + InterState → new ServerState
 *
 * Dataset Mapping:
 * - federate() finds datasets using mapping from task.yaml
 * - By default: 'data' arg is mapped to task.yaml/dataset value
 * - For multiple datasets: use task.yaml/datasets with custom arg names
 *   Example in task.yaml:
 *     datasets:
 *       - data1: federatedCompute/dataset1
 *       - data2: federatedCompute/dataset2
 *   Then in federate():
 *     fun federate(state: AgentState, data1: Sequence<Record1>, data2: Sequence<Record2>)
 *
 * Key Concepts:
 * - ServerState: Global state maintained by driver across iterations
 * - AgentState: Local state on each agent device
 * - InterState: Intermediate data passed through iteration
 * - AggrState: Aggregated result from all agents
 * - Data never leaves agent devices, only computed results are shared
 */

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
  return AgentState(0) to InterState(interCount = serverState.totalCount)
}

fun federate(state: AgentState, data: Sequence<DataRecord>): AgentState {
  return AgentState(state.localCount + data.sumOf { it.count })
}

fun aggregate(agentStates: Sequence<AgentState>): AggrState {
  return AggrState(agentStates.map { it.localCount }.sum())
}

fun finalize(aggrState: AggrState, interState: InterState): ServerState {
  return ServerState(aggrState.aggCount + interState.interCount)
}

// Optional functionality
// test() will be executed on run: ifed test
fun test() {
  val serverState = init().also { println("init() => $it") }
  val (agentState, interState) = prepare(serverState).also { println("prepare() => $it") }
  println("agent 1:")
  val dataset1 = sequenceOf(DataRecord(5), DataRecord(3)).also { println(" dataset = ${it.toList()}") }
  val agentState1 = federate(agentState, dataset1).also { println(" federate() => $it") }
  println("agent 2:")
  val dataset2 = sequenceOf(DataRecord(7), DataRecord(2)).also { println(" dataset = ${it.toList()}") }
  val agentState2 = federate(agentState, dataset2).also { println(" federate() => $it") }
  val aggrState = aggregate(sequenceOf(agentState1, agentState2)).also { println("aggregate() => $it") }
  val finalState = finalize(aggrState, interState).also { println("finalize() => $it") }
}

// simulate() will provide agent configuration on run: ifed run <task> --simulate
data class Agent(
  val population = "jetbrains"
  val apps = mapOf(
    "federatedCompute": mapOf(
      "selfTest": sequenceOf<DataRecord>(DataRecord(5), DataRecord(3))
    )
  )
)
fun simulate() = sequence(
  Agent(
    population = "jetbrains",
    apps = mapOf(
      "federatedCompute": mapOf(
        "selfTest": sequenceOf<DataRecord>(DataRecord(5), DataRecord(3))
      )
    )
  )
)
