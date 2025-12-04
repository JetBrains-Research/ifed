#!/usr/bin/env kotlin

data class ModelState(val weights: List<Double>, val bias: Double)
data class TrainingData(val features: List<Double>, val label: Double)

fun federate(state: ModelState, data: Sequence<TrainingData>): ModelState {
  // Simple federated learning: average gradients from local data
  val dataList = data.toList()
  if (dataList.isEmpty()) return state

  val learningRate = 0.01
  val newWeights = state.weights.mapIndexed { i, w ->
    val gradient = dataList.sumOf { sample ->
      val prediction = state.weights.zip(sample.features).sumOf { it.first * it.second } + state.bias
      val error = prediction - sample.label
      error * sample.features[i]
    } / dataList.size
    w - learningRate * gradient
  }

  val biasGradient = dataList.sumOf { sample ->
    val prediction = state.weights.zip(sample.features).sumOf { it.first * it.second } + state.bias
    prediction - sample.label
  } / dataList.size
  val newBias = state.bias - learningRate * biasGradient

  return ModelState(newWeights, newBias)
}
