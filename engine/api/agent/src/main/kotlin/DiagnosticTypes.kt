package org.jetbrains.ifed.engine.api.agent

import kotlinx.serialization.Serializable
import org.jetbrains.ifed.dataset.api.Dataset

@Dataset("Diag")
data class DiagnosticRecord(val x: Int, val y: Float)

@Serializable
enum class DiagnosticProbe { CPU, GPU }

@Serializable
data class DiagnoseRequest(
  val datasetName: String,
  val datasetVersion: String,
  val probe: DiagnosticProbe = DiagnosticProbe.CPU,
)

@Serializable
data class DiagnoseResult(
  val engineType: String,
  val available: Boolean,
  val error: String? = null,
)

@Serializable
data class DiagnoseResponse(
  val engines: List<DiagnoseResult> = emptyList(),
  val sandboxHeapMb: Int? = null,
  val gpuAvailable: Boolean? = null,
  val gpuName: String? = null,
  val gpuDevice: String? = null,
  val sandboxMemoryLimitMb: Int? = null,
  val sandboxDirectMemoryMb: Int? = null,
  val sandboxMaterializationMb: Int? = null,
  val sandboxMemoryLimitEnforced: Boolean? = null,
  val gpuError: String? = null,
)
