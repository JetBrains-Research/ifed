/**
 * Agent-side computation for the multi-file plan.
 *
 * Demonstrates that the agent's `federate()` step can live in its own
 * file. It freely references `AgentState` (defined in `Plan.kt`) and
 * `CountsRecord` (defined in `Datasets.kt`) — every `.kt` file under
 * `src/main/kotlin/` is concatenated into one compilation unit.
 */

fun federate(state: AgentState, counts: Sequence<CountsRecord>): AgentState {
  val localSum = counts.sumOf { it.count }
  return AgentState(runningTotal = state.runningTotal + localSum)
}
