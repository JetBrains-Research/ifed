data class DiagState(val value: Int)
data class DiagRecord(val x: Int)
fun federate(state: DiagState, diag: Sequence<DiagRecord>): DiagState = DiagState(state.value + diag.count())
