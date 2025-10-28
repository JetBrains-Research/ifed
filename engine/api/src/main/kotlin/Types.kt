package org.jetbrains.ifed.engine.api

//TIP To <b>Run</b> code, press <shortcut actionId="Run"/> or
// click the <icon src="AllIcons.Actions.Execute"/> icon in the gutter.
enum class ComputationEngineType {
    JSON,
    TFF,
}

data class ComputationEngine(
    val type: ComputationEngineType = ComputationEngineType.JSON,
    val version: String = "",
)