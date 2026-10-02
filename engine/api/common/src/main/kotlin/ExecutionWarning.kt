package org.jetbrains.ifed.engine.api.common

import kotlinx.coroutines.asContextElement
import org.jetbrains.ifed.common.serialize.jsonMapper
import org.jetbrains.ifed.common.std.NoArg

enum class WarningReason(val description: String, val hint: String) {
  MPS_PRECISION_REDUCED("float64 was converted to float32 for MPS.", "Select CPU or restrict GPU execution to CUDA to preserve float64 precision."),
  DIAGNOSTICS_TRUNCATED("Additional warning details were omitted.", "Reduce the number of fields requiring precision conversion to see every warning."),
}

@NoArg
data class ExecutionWarning(val reason: WarningReason, val stage: ExecutionStage, val field: DiagnosticField?) {
  fun valid(): Boolean = field?.valid() != false
  fun key(): String = "${reason.name}:${stage.name}:${field?.key().orEmpty()}"

  companion object { const val MAX_WARNINGS = 64 }
}

class WarningCollector {
  private val warnings = linkedSetOf<ExecutionWarning>()
  private var overflow = false

  @Synchronized fun add(warning: ExecutionWarning) {
    if (!warning.valid() || warning in warnings) return
    if (warnings.size < ExecutionWarning.MAX_WARNINGS - 1) warnings.add(warning) else overflow = true
  }

  @Synchronized fun snapshot(): List<ExecutionWarning> = warnings.sortedBy { it.key() } +
    if (overflow) listOf(ExecutionWarning(WarningReason.DIAGNOSTICS_TRUNCATED, ExecutionStage.UNKNOWN, null)) else emptyList()
}

object ExecutionWarnings {
  private val collector = ThreadLocal<WarningCollector?>()
  fun context(value: WarningCollector) = collector.asContextElement(value)
  fun report(warning: ExecutionWarning) { collector.get()?.add(warning) }
}

private val warningMapper = jsonMapper()
fun encodeWarnings(warnings: List<ExecutionWarning>): String = warningMapper.writeValueAsString(warnings)
fun decodeWarnings(json: String): List<ExecutionWarning> {
  if (json.isEmpty() || json.length > 65536) return emptyList()
  return try {
    warningMapper.readValue(json, Array<ExecutionWarning>::class.java).toList()
      .takeIf { it.size <= ExecutionWarning.MAX_WARNINGS && it.all(ExecutionWarning::valid) }.orEmpty()
  } catch (_: Exception) { emptyList() }
}
