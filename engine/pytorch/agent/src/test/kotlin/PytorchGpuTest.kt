package org.jetbrains.ifed.engine.pytorch.agent

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.engine.api.common.ExecutionWarnings
import org.jetbrains.ifed.engine.api.common.WarningCollector
import org.jetbrains.ifed.engine.api.common.WarningReason
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetReader
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.DatasetStorageView
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.pytorch.common.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import org.jetbrains.ifed.engine.api.common.ExecutionFailure
import org.jetbrains.ifed.engine.api.common.FailureReason
import org.jetbrains.ifed.engine.api.common.DiagnosticType

@Tag("pytorch")
class PytorchGpuTest {
  companion object {
    val venvDir: Path = Path.of(requireNotNull(System.getProperty("pytorch.test.venv")))

    val bridge: LibtorchBridge by lazy {
      val bridgePath = Path.of(requireNotNull(System.getProperty("pytorch.agent.bridge.path")))
      runBlocking { LibtorchBridge.create(bridgePath) }
    }

    private const val PLAN_PY = """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import Dict, NamedTuple, Optional
from ifed import Dataset, Float, FederatedModel, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Optional[Dict[str, torch.Tensor]]
    metrics: Dict[str, float]

class Train(Dataset):
    x0 = Float()
    x1 = Float()
    y = Float()

class TrivialModel(FederatedModel):
    def __init__(self):
        super().__init__(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.1), local_epochs=1),
            batch_size=4,
        )
        self.linear = nn.Linear(2, 1)

    def source(self, train: Train) -> Dict[str, torch.Tensor]:
        return train.tensors()

    def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        x = torch.stack([data['x0'], data['x1']], dim=1)
        return self.linear(x)

    def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return F.mse_loss(output.squeeze(), data['y'].float())

    def load(self, state: AgentState) -> None:
        load_params(state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(), metrics={"_": 0.0})

def init() -> AgentState:
    return AgentState(params=None, metrics={"_": 0.0})
"""
  }

  @TempDir
  lateinit var tmpDir: Path

  @Test
  fun `detectDevice returns cpu, cuda, or mps`() {
    val device = bridge.detectDevice()
    assertTrue(device in listOf("cpu", "cuda", "mps"), "detectDevice should return 'cpu', 'cuda', or 'mps', got: $device")

    if (bridge.isGpuAvailable()) {
      assertTrue(device == "cuda" || device == "mps", "detectDevice should return a GPU device when GPU is available")
      val gpuName = bridge.gpuDeviceName()
      assertTrue(gpuName.isNotBlank(), "gpuDeviceName should not be blank when GPU is available")
      println("GPU detected: $device ($gpuName)")
    } else {
      assertEquals("cpu", device, "detectDevice should return 'cpu' when no GPU is available")
      println("No GPU detected")
    }

    assertEquals(device != "cpu", bridge.isGpuAvailable(), "isGpuAvailable should match detectDevice")
  }

  @Test
  fun `federate on gpu produces valid output and logs device usage`() = runTest {
    assumeTrue(bridge.isGpuAvailable(), "No GPU available, skipping GPU training test")
    val expectedDevice = bridge.detectDevice()
    val (ctx, _) = prepareFederateContext(device = expectedDevice)

    val logMessages = captureEngineLog {
      PytorchAgentEngine(ctx.storage, bridge).federate(ctx.context)
    }

    val deviceLog = logMessages.find { it.contains("PyTorch federate phase") }
    assertNotNull(deviceLog, "Expected log message about federate phase, got: $logMessages")
    assertTrue(deviceLog.contains("device=$expectedDevice"), "Expected device=$expectedDevice in log, got: $deviceLog")
    assertTrue(deviceLog.contains("requested=$expectedDevice"), "Expected requested=$expectedDevice in log, got: $deviceLog")

    verifyOutputState(ctx.context.output)
  }

  @Test
  fun `gpu federate writes cpu tensors to state archive`() = runTest {
    assumeTrue(bridge.isGpuAvailable(), "No GPU available, skipping")
    val device = bridge.detectDevice()
    val (ctx, _) = prepareFederateContext(device = device)

    PytorchAgentEngine(ctx.storage, bridge).federate(ctx.context)

    val devices = readTensorDevices(Path.of(ctx.context.output))
    assertTrue(devices.isNotEmpty(), "State archive should contain at least one tensor")
    for ((name, dev) in devices) {
      assertEquals("cpu", dev,
        "Tensor '$name' should be on CPU in state archive, but was on '$dev'")
    }
  }

  @Test
  fun `federate with device=cpu ignores available gpu`() = runTest {
    assumeTrue(bridge.isGpuAvailable(), "No GPU available, skipping CPU-force test")
    val (ctx, _) = prepareFederateContext(device = "cpu")

    val logMessages = captureEngineLog {
      PytorchAgentEngine(ctx.storage, bridge).federate(ctx.context)
    }

    val deviceLog = logMessages.find { it.contains("PyTorch federate phase") }
    assertNotNull(deviceLog, "Expected log message about federate phase")
    assertTrue(deviceLog.contains("device=cpu"), "Expected device=cpu in log, got: $deviceLog")
    assertTrue(deviceLog.contains("requested=cpu"), "Expected requested=cpu in log, got: $deviceLog")

    assertTrue(Files.exists(Path.of(ctx.context.output)), "Output state should exist")
  }

  @Test
  fun `MPS precision conversion reports warnings across JNI`() = runTest {
    assumeTrue(bridge.detectDevice() == "mps", "MPS unavailable")
    val source = PLAN_PY.replace("nn.Linear(2, 1)", "nn.Linear(2, 1).double()")
      .replace("return self.linear(x)", "return self.linear(x.to(self.linear.weight.dtype)).float()")
    val (ctx, _) = prepareFederateContext("mps", source)
    val warnings = WarningCollector()
    withContext(ExecutionWarnings.context(warnings)) { PytorchAgentEngine(ctx.storage, bridge).federate(ctx.context) }
    assertEquals(setOf("linear.weight", "linear.bias"), warnings.snapshot().map { it.field!!.name }.toSet())
    assertTrue(warnings.snapshot().all { it.reason == WarningReason.MPS_PRECISION_REDUCED })
    verifyOutputState(ctx.context.output)
  }

  @Test
  fun `dynamic MPS double precision still respects fallback policy`() = runTest {
    assumeTrue(bridge.detectDevice() == "mps", "MPS unavailable")
    val source = PLAN_PY.replace("return self.linear(x)", "return self.linear(x.double().float())")
    val (ctx, _) = prepareFederateContext("mps", source)
    val engine = PytorchAgentEngine(ctx.storage, bridge)
    val error = assertFailsWith<ExecutionFailure> { engine.federate(ctx.context) }
    assertEquals(FailureReason.MPS_DTYPE_UNSUPPORTED, error.reason)
    engine.federate(ctx.context.copy(allowCpuFallback = true))
    verifyOutputState(ctx.context.output)
  }

  private data class FederateFixture(
    val context: FederateContext,
    val storage: DatasetStorageView,
  )

  private fun prepareFederateContext(device: String, source: String = PLAN_PY): Pair<FederateFixture, Path> {
    val planPy = tmpDir.resolve("plan.py")
    Files.writeString(planPy, source)

    val fixtureDir = tmpDir.resolve("fixtures")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir)

    val ptplanPath = tmpDir.resolve("plan.ptplan")
    PytorchAgentPlanBundle(compileResult.modelPt, compileResult.configJson).save(ptplanPath)

    val records = (0 until 8).map { i ->
      DatasetRecord(
        mapOf(
          "x0" to i.toFloat(),
          "x1" to (i + 1).toFloat(),
          "y" to (i + (i + 1)).toFloat(),
        )
      )
    }
    val storage = GpuTestDatasetStorage(mapOf("Train:v1" to records))

    val inputState = requireNotNull(compileResult.initState) { "Test plan must produce init_state.pt" }

    val outputState = tmpDir.resolve("output_$device.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState.toString(),
      output = outputState,
      datasets = mapOf("Train" to listOf("v1")),
      device = device,
      taskId = "",
    )

    return FederateFixture(ctx, storage) to inputState
  }

  private suspend fun captureEngineLog(block: suspend () -> Unit): List<String> {
    val logAppender = ListAppender<ILoggingEvent>()
    logAppender.start()
    val engineLogger = LoggerFactory.getLogger(PytorchAgentEngine::class.java) as Logger
    engineLogger.addAppender(logAppender)
    try {
      block()
      return logAppender.list.map { it.formattedMessage }
    } finally {
      engineLogger.detachAppender(logAppender)
      logAppender.stop()
    }
  }

  private fun readTensorDevices(statePath: Path): List<Pair<String, String>> {
    val script = """
import sys, json, torch

path = sys.argv[1]
with open(path, "rb") as f:
    magic = f.read(4)
if magic == b"PK\x03\x04":
    loaded = torch.jit.load(path).get_state()
elif magic == b"IFED":
    with open(path, "rb") as f:
        buf = f.read()
    loaded = torch._C._pickle_load_obj(buf[8:])
else:
    raise RuntimeError("unrecognized format: " + repr(magic))

result = []
for field in loaded:
    if isinstance(field, dict):
        for name, v in field.items():
            if isinstance(v, torch.Tensor):
                result.append({"name": name, "device": str(v.device)})
print(json.dumps(result))
"""
    val scriptFile = tmpDir.resolve("check_devices_${System.nanoTime()}.py").toFile()
    scriptFile.writeText(script)
    val python = venvDir.resolve("bin/python").toString()
    val proc = ProcessBuilder(python, scriptFile.absolutePath, statePath.toString())
      .redirectErrorStream(true)
      .start()
    val output = proc.inputStream.bufferedReader().readText()
    val exit = proc.waitFor()
    check(exit == 0) { "device check failed (exit $exit): $output" }
    scriptFile.delete()
    val mapper = com.fasterxml.jackson.databind.ObjectMapper()
    @Suppress("UNCHECKED_CAST")
    val entries = mapper.readValue(
      output.lines().last { it.startsWith("[") },
      mapper.typeFactory.constructCollectionType(
        List::class.java,
        mapper.typeFactory.constructMapType(Map::class.java, String::class.java, String::class.java),
      ),
    ) as List<Map<String, String>>
    return entries.map { it["name"]!! to it["device"]!! }
  }

  private fun verifyOutputState(outputStatePath: String) {
    assertTrue(Files.exists(Path.of(outputStatePath)), "Output state should exist")
    assertTrue(Files.size(Path.of(outputStatePath)) > 0, "Output state should not be empty")
    val outStats = StateArchiveTestUtil.readStateArchive(venvDir, Path.of(outputStatePath), tmpDir)
    assertTrue(outStats.tensorNames.isNotEmpty(), "Output state should contain trained parameters")
    for (s in outStats.tensorStats) {
      assertEquals(0L, s.nanCount, "Tensor '${s.name}' should have no NaN values after training")
      assertEquals(0L, s.infCount, "Tensor '${s.name}' should have no Inf values after training")
    }
  }
}

private class GpuTestDatasetStorage(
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
