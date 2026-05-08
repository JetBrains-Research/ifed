package org.jetbrains.ifed.engine.pytorch.agent

import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetReader
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.DatasetStorageView
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.pytorch.common.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.random.Random
import kotlin.test.assertTrue
import kotlin.time.measureTime

private class PerfDatasetStorageView(
  private val datasets: Map<String, List<DatasetRecord>>,
) : DatasetStorageView {
  override fun openToRead(id: DatasetIdentity): DatasetReader {
    val data = datasets["${id.name}:${id.version}"] ?: datasets[id.name]
    ?: throw IllegalArgumentException("Dataset '${id.name}' version '${id.version}' not found")
    return object : DatasetReader {
      override suspend fun count() = data.size.toLong()
      override suspend fun iterate() = data.asSequence()
      override fun close() {}
    }
  }
}

@Tag("performance")
class PytorchAgentPerformanceTest {
  companion object {
    val venvDir: Path = Path.of(requireNotNull(System.getProperty("pytorch.test.venv")))

    val bridge: LibtorchBridge by lazy {
      val bridgePath = Path.of(requireNotNull(System.getProperty("pytorch.agent.bridge.path")))
      runBlocking { LibtorchBridge.create(bridgePath) }
    }

    private const val TRIVIAL_PLAN_PY = """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Train(Dataset):
    x0 = field(float)
    x1 = field(float)
    y = field(float)

class TrivialModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.linear = nn.Linear(2, 1)

    def forward(self, data: Train) -> torch.Tensor:
        x = torch.stack([data.x0, data.x1], dim=1)
        return self.linear(x)

    def loss(self, output: torch.Tensor, data: Train) -> torch.Tensor:
        return F.mse_loss(output.squeeze(), data.y.float())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.1), local_epochs=1),
            batch_size=4,
        )
"""

    private const val MEDIUM_PLAN_PY = """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Train(Dataset):
    f0 = field(float)
    f1 = field(float)
    f2 = field(float)
    f3 = field(float)
    f4 = field(float)
    f5 = field(float)
    f6 = field(float)
    f7 = field(float)
    f8 = field(float)
    f9 = field(float)
    y = field(float)

class MediumModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc1 = nn.Linear(10, 64)
        self.fc2 = nn.Linear(64, 32)
        self.fc3 = nn.Linear(32, 1)
        self.relu = nn.ReLU()

    def forward(self, data: Train) -> torch.Tensor:
        x = torch.stack([data.f0, data.f1, data.f2, data.f3, data.f4, data.f5, data.f6, data.f7, data.f8, data.f9], dim=1)
        x = self.relu(self.fc1(x))
        x = self.relu(self.fc2(x))
        return self.fc3(x)

    def loss(self, output: torch.Tensor, data: Train) -> torch.Tensor:
        return F.mse_loss(output.squeeze(), data.y.float())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01, momentum=0.9, weight_decay=1e-4), local_epochs=1),
            batch_size=16,
        )
"""
  }

  @org.junit.jupiter.api.io.TempDir
  lateinit var tmpDir: Path

  private lateinit var trivialPlanPath: Path
  private lateinit var trivialInputState: String
  private lateinit var trivialConfig: FederateConfigJson

  private lateinit var mediumPlanPath: Path
  private lateinit var mediumInputState: String
  private lateinit var mediumConfig: FederateConfigJson

  @BeforeEach
  fun setUp() {
    val trivialDir = tmpDir.resolve("trivial")
    val trivialPlanPy = trivialDir.resolve("plan.py")
    Files.createDirectories(trivialDir)
    Files.writeString(trivialPlanPy, TRIVIAL_PLAN_PY)
    val trivialFixtures = trivialDir.resolve("fixtures")
    val trivialResult = PytorchCompiler.compile(venvDir, trivialPlanPy, trivialFixtures, exportWeights = true, extractConfig = true)
    trivialConfig = requireNotNull(trivialResult.federateConfig)

    trivialPlanPath = trivialDir.resolve("plan.ptplan")
    PytorchAgentPlanBundle(trivialFixtures.resolve("model.pt"), trivialConfig).save(trivialPlanPath)

    val trivialWeights = trivialFixtures.resolve("input_weights.safetensors")
    val trivialInputStatePath = trivialDir.resolve("input.state")
    StateArchiveTestUtil.buildAgentStateArchive(venvDir, trivialWeights, trivialInputStatePath, tmpDir)
    trivialInputState = trivialInputStatePath.toString()

    val mediumDir = tmpDir.resolve("medium")
    val mediumPlanPy = mediumDir.resolve("plan.py")
    Files.createDirectories(mediumDir)
    Files.writeString(mediumPlanPy, MEDIUM_PLAN_PY)
    val mediumFixtures = mediumDir.resolve("fixtures")
    val mediumResult = PytorchCompiler.compile(venvDir, mediumPlanPy, mediumFixtures, exportWeights = true, extractConfig = true)
    mediumConfig = requireNotNull(mediumResult.federateConfig)

    mediumPlanPath = mediumDir.resolve("plan.ptplan")
    PytorchAgentPlanBundle(mediumFixtures.resolve("model.pt"), mediumConfig).save(mediumPlanPath)

    val mediumWeights = mediumFixtures.resolve("input_weights.safetensors")
    val mediumInputStatePath = mediumDir.resolve("input.state")
    StateArchiveTestUtil.buildAgentStateArchive(venvDir, mediumWeights, mediumInputStatePath, tmpDir)
    mediumInputState = mediumInputStatePath.toString()
  }

  private fun generateTrivialDataset(size: Int, rng: Random): List<DatasetRecord> {
    return (0 until size).map {
      val x0 = rng.nextFloat()
      val x1 = rng.nextFloat()
      DatasetRecord(mapOf("x0" to x0, "x1" to x1, "y" to (x0 + x1)))
    }
  }

  private fun generateMediumDataset(size: Int, rng: Random): List<DatasetRecord> {
    return (0 until size).map {
      val fields = mutableMapOf<String, Any?>()
      var target = 0f
      for (i in 0 until 10) {
        val v = rng.nextFloat()
        fields["f$i"] = v
        target += v * (i + 1)
      }
      fields["y"] = target
      DatasetRecord(fields)
    }
  }

  private fun reportTimings(label: String, durationsMs: List<Double>) {
    val sorted = durationsMs.sorted()
    val min = sorted.first()
    val max = sorted.last()
    val avg = sorted.average()
    val p50 = sorted[sorted.size / 2]
    val p95 = sorted[(sorted.size * 0.95).toInt().coerceAtMost(sorted.size - 1)]
    println("[$label] iterations=${sorted.size}, min=%.1fms, max=%.1fms, avg=%.1fms, p50=%.1fms, p95=%.1fms".format(min, max, avg, p50, p95))
  }

  private fun runBenchmark(
    label: String,
    planPath: Path,
    inputState: String,
    datasets: Map<String, List<DatasetRecord>>,
    datasetVersions: Map<String, List<String>>,
    warmupIterations: Int = 3,
    measureIterations: Int = 10,
  ) = runBlocking {
    val storage = PerfDatasetStorageView(datasets)
    val engine = PytorchAgentEngine(storage, bridge)

    repeat(warmupIterations) { i ->
      val output = tmpDir.resolve("warmup_${label}_$i.state").toString()
      engine.federate(FederateContext(plan = planPath.toString(), input = inputState, output = output, datasets = datasetVersions))
      assertTrue(Files.size(Path.of(output)) > 0)
    }

    val durationsMs = mutableListOf<Double>()
    repeat(measureIterations) { i ->
      val output = tmpDir.resolve("measure_${label}_$i.state").toString()
      val elapsed = measureTime {
        engine.federate(FederateContext(plan = planPath.toString(), input = inputState, output = output, datasets = datasetVersions))
      }
      durationsMs.add(elapsed.inWholeNanoseconds / 1_000_000.0)
    }

    reportTimings(label, durationsMs)
  }

  @Test
  fun testTrivialModelSmallDataset() {
    val rng = Random(42)
    val records = generateTrivialDataset(32, rng)
    runBenchmark(
      label = "TrivialModel(2→1, 32 records)",
      planPath = trivialPlanPath,
      inputState = trivialInputState,
      datasets = mapOf("Train:v1" to records),
      datasetVersions = mapOf("Train" to listOf("v1")),
    )
  }

  @Test
  fun testTrivialModelMediumDataset() {
    val rng = Random(42)
    val records = generateTrivialDataset(1_000, rng)
    runBenchmark(
      label = "TrivialModel(2→1, 1000 records)",
      planPath = trivialPlanPath,
      inputState = trivialInputState,
      datasets = mapOf("Train:v1" to records),
      datasetVersions = mapOf("Train" to listOf("v1")),
    )
  }

  @Test
  fun testTrivialModelLargeDataset() {
    val rng = Random(42)
    val records = generateTrivialDataset(10_000, rng)
    runBenchmark(
      label = "TrivialModel(2→1, 10000 records)",
      planPath = trivialPlanPath,
      inputState = trivialInputState,
      datasets = mapOf("Train:v1" to records),
      datasetVersions = mapOf("Train" to listOf("v1")),
    )
  }

  @Test
  fun testMediumModelSmallDataset() {
    val rng = Random(42)
    val records = generateMediumDataset(64, rng)
    runBenchmark(
      label = "MediumModel(10→64→32→1, 64 records)",
      planPath = mediumPlanPath,
      inputState = mediumInputState,
      datasets = mapOf("Train:v1" to records),
      datasetVersions = mapOf("Train" to listOf("v1")),
    )
  }

  @Test
  fun testMediumModelLargeDataset() {
    val rng = Random(42)
    val records = generateMediumDataset(10_000, rng)
    runBenchmark(
      label = "MediumModel(10→64→32→1, 10000 records)",
      planPath = mediumPlanPath,
      inputState = mediumInputState,
      datasets = mapOf("Train:v1" to records),
      datasetVersions = mapOf("Train" to listOf("v1")),
    )
  }

  @Test
  fun testLocalEpochsScaling() {
    val rng = Random(42)
    val records = generateTrivialDataset(200, rng)

    for (epochs in listOf(1, 3, 5)) {
      val config = trivialConfig.copy(flow = trivialConfig.flow.copy(localEpochs = epochs))
      val planPath = tmpDir.resolve("plan_epochs_$epochs.ptplan")
      val modelPt = tmpDir.resolve("trivial/fixtures/model.pt")
      PytorchAgentPlanBundle(modelPt, config).save(planPath)

      runBenchmark(
        label = "TrivialModel(epochs=$epochs, 200 records)",
        planPath = planPath,
        inputState = trivialInputState,
        datasets = mapOf("Train:v1" to records),
        datasetVersions = mapOf("Train" to listOf("v1")),
        warmupIterations = 2,
        measureIterations = 5,
      )
    }
  }
}
