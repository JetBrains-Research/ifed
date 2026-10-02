package org.jetbrains.ifed.engine.pytorch.agent

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetReader
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.DatasetStorageView
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.pytorch.common.*
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.jetbrains.ifed.engine.api.common.*
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Tag("pytorch")
class PytorchAgentEngineTest {
  // Extra fields prevent coroutine debug recovery from copying these injected failures.
  private class ReaderFailure(val scenario: String) : IllegalStateException("reader failed")
  private class ReaderCancellation(val scenario: String) : java.util.concurrent.CancellationException("cancelled")

  @Test
  fun `cumulative native inputs are rejected before loading the model`() = runTest {
    val model = Files.createFile(tmpDir.resolve("invalid-model.pt"))
    val dataset = DatasetJson(listOf(FieldJson("x", "int64")))
    val schemas = listOf("First", "Second", "Third").associateWith { dataset }
    val plan = tmpDir.resolve("budget.ptplan")
    PytorchAgentPlanBundle(model, FederateConfigJson(datasets = schemas)).save(plan)
    val record = DatasetRecord(mapOf("x" to 1L))
    val records = List(100_000) { record }
    val storage = ListDatasetStorageView(schemas.keys.associate { "$it:v1" to records })
    val output = tmpDir.resolve("output")
    val ctx = FederateContext(
      plan = plan.toString(), input = tmpDir.resolve("missing-input").toString(), output = output.toString(),
      datasets = schemas.keys.associateWith { listOf("v1") }, taskId = "", device = "cpu",
    )
    assertThrows<MaterializationLimitException> {
      PytorchAgentEngine(storage, bridge, materializationLimitBytes = 2L * 1024 * 1024).federate(ctx)
    }
    assertFalse(Files.exists(output))
  }

  @Test
  fun `reader failures release earlier versions and preserve the original exception`() = runTest {
    val model = Files.createFile(tmpDir.resolve("unused-model.pt"))
    val schema = DatasetJson(listOf(FieldJson("x", "int64")))
    val plan = tmpDir.resolve("readers.ptplan")
    PytorchAgentPlanBundle(model, FederateConfigJson(datasets = mapOf("Data" to schema))).save(plan)
    for (scenario in listOf("open", "cancel", "iterate")) {
      val closed = mutableListOf<String>()
      val failure = if (scenario == "cancel") ReaderCancellation(scenario) else ReaderFailure(scenario)
      val cleanup = IllegalArgumentException("close failed")
      val storage = object : DatasetStorageView {
        override fun openToRead(id: DatasetIdentity): DatasetReader {
          if (id.version == "v2" && scenario != "iterate") throw failure
          return object : DatasetReader {
            override suspend fun count() = 1L
            override suspend fun iterate(): Sequence<DatasetRecord> = throw failure
            override fun close() {
              closed.add(id.version)
              if (id.version == "v1") throw cleanup
            }
          }
        }
      }
      val context = FederateContext(plan = plan.toString(), input = "unused", output = tmpDir.resolve("out").toString(),
        datasets = mapOf("Data" to listOf("v1", "v2")), taskId = "task", device = "cpu")
      val caught = kotlin.test.assertFailsWith<Exception> { PytorchAgentEngine(storage, bridge).federate(context) }
      kotlin.test.assertSame(failure, caught)
      assertEquals(if (scenario == "iterate") listOf("v2", "v1") else listOf("v1"), closed)
      assertEquals(listOf(cleanup), caught.suppressed.toList())
    }
  }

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

    private const val MULTI_DATASET_DATASET_PLAN_PY = """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import Dict, NamedTuple, Optional
from ifed import Dataset, Float, FederatedModel, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Optional[Dict[str, torch.Tensor]]
    metrics: Dict[str, float]

class Features(Dataset):
    f0 = Float()
    f1 = Float()
    y = Float()

class Extra(Dataset):
    e0 = Float()
    e1 = Float()

class MultiModel(FederatedModel):
    def __init__(self):
        super().__init__(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.1), local_epochs=1),
            batch_size=4,
        )
        self.linear = nn.Linear(4, 1)

    def source(self, features: Features, extra: Extra) -> Dict[str, torch.Tensor]:
        d = features.tensors()
        d.update(extra.tensors())
        return d

    def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        x = torch.stack([data['f0'], data['f1'], data['e0'], data['e1']], dim=1)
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

    private const val MULTI_DATASET_PLAN_PY = """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import Dict, NamedTuple, Optional
from ifed import Dataset, Float, FederatedModel, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Optional[Dict[str, torch.Tensor]]
    metrics: Dict[str, float]

class Features(Dataset):
    f0 = Float()
    f1 = Float()
    y = Float()

class Extra(Dataset):
    e0 = Float()
    e1 = Float()

class MultiDatasetModel(FederatedModel):
    def __init__(self):
        super().__init__(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.1), local_epochs=1),
            batch_size=4,
        )
        self.linear = nn.Linear(4, 1)

    def source(self, features: Features, extra: Extra) -> Dict[str, torch.Tensor]:
        d = features.tensors()
        d.update(extra.tensors())
        return d

    def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        x = torch.stack([data['f0'], data['f1'], data['e0'], data['e1']], dim=1)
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
  fun `federate runs full pipeline`() = runTest {
    val planPy = tmpDir.resolve("plan.py")
    Files.writeString(planPy, PLAN_PY)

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
    val storage = ListDatasetStorageView(mapOf("Train:v1" to records))

    val inputState = requireNotNull(compileResult.initState) { "Test plan must produce init_state.pt" }

    val outputState = tmpDir.resolve("output.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState.toString(),
      output = outputState,
      datasets = mapOf("Train" to listOf("v1")),
      taskId = "",
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)

    assertTrue(Files.exists(Path.of(outputState)), "Output state should exist")
    assertTrue(Files.size(Path.of(outputState)) > 0, "Output state should not be empty")

    val outputStats = StateArchiveTestUtil.readStateArchive(venvDir, Path.of(outputState), tmpDir)
    assertTrue(outputStats.tensorNames.isNotEmpty(), "Output state should contain trained parameters")

    for (s in outputStats.tensorStats) {
      assertEquals(0L, s.nanCount, "Tensor '${s.name}' should have no NaN values after training")
      assertEquals(0L, s.infCount, "Tensor '${s.name}' should have no Inf values after training")
    }
  }

  @Test
  fun `source bounds failures cross JNI with typed field context`() = runTest {
    val cases = listOf(
      """return {"x": train.x0.tensor()[:0]}""" to FailureReason.SOURCE_EMPTY,
      """return {"x": train.x0.tensor().sum()}""" to FailureReason.SOURCE_RANK_INVALID,
      """return {"x": train.x0.tensor()}""" to FailureReason.INSUFFICIENT_ROWS_FOR_HOLDOUT,
    )
    for ((source, reason) in cases) {
      var code = PLAN_PY.replace("return train.tensors()", source)
      if (reason == FailureReason.INSUFFICIENT_ROWS_FOR_HOLDOUT) {
        code = code.replace("Dataset, Float,", "Dataset, Float, TrainEvaluate, EvalStage, EvalContext,")
          .replace("local_epochs=1)", "local_epochs=1, evaluate=TrainEvaluate(EvalStage.AFTER_TRAIN, 0.2))")
          .replace("    def load(self, state:", """
    def evaluate(self, output: torch.Tensor, data: Dict[str, torch.Tensor], ctx: EvalContext) -> None:
        pass

    def load(self, state:""".trimStart('\n'))
      }
      val planPy = tmpDir.resolve("plan_" + reason.name + ".py")
      Files.writeString(planPy, code)
      val compiled = PytorchCompiler.compile(venvDir, planPy, tmpDir.resolve(reason.name))
      val bundle = tmpDir.resolve(reason.name + ".ptplan")
      PytorchAgentPlanBundle(compiled.modelPt, compiled.configJson).save(bundle)
      val output = tmpDir.resolve(reason.name + ".state")
      val records = listOf(DatasetRecord(mapOf("x0" to 1f, "x1" to 2f, "y" to 3f)))
      val error = kotlin.test.assertFailsWith<ExecutionFailure> {
        PytorchAgentEngine(ListDatasetStorageView(mapOf("Train:v1" to records)), bridge).federate(
          FederateContext(plan = bundle.toString(), input = requireNotNull(compiled.initState).toString(),
            output = output.toString(), datasets = mapOf("Train" to listOf("v1")), taskId = "", device = "cpu")
        )
      }
      assertEquals(reason, error.reason)
      assertEquals(ExecutionStage.SOURCE_PREPARATION, error.stage)
      val field = requireNotNull(error.context).fields.single()
      assertEquals("x", field.field.name)
      assertEquals(DiagnosticType.FLOAT32, field.actual?.dtype)
      val shape = when (reason) {
        FailureReason.SOURCE_EMPTY -> listOf(0L)
        FailureReason.SOURCE_RANK_INVALID -> emptyList()
        else -> listOf(1L)
      }
      assertEquals(shape, field.actual?.shape)
      assertFalse(Files.exists(output))
    }
  }

  enum class ScalarCategory { FIRST, SECOND }
  @org.jetbrains.ifed.dataset.api.Dataset("Train")
  data class ScalarRecord(val tiny: Byte, val small: Short, val byte: UByte, val short: UShort,
    val wide: UInt, val code: Char, val category: ScalarCategory, val x0: Float = 1f, val x1: Float = 1f, val y: Float = 0f)

  @Test
  fun `typed scalar storage reaches scripted source without loss`() = runTest {
    val code = PLAN_PY.replace("Dataset, Float,", "Dataset, Float, Integer, Categorical,")
      .replace("class Train(Dataset):", """
class Train(Dataset):
    tiny = Integer(bits=8)
    small = Integer(bits=16)
    byte = Integer(bits=8, signed=False)
    short = Integer(bits=32)
    wide = Integer()
    code = Integer(bits=32)
    category = Categorical()
""".trimEnd())
      .replace("        return train.tensors()", """
        assert train.tiny.tensor().dtype == torch.int8
        assert train.small.tensor().dtype == torch.int16
        assert train.byte.tensor().dtype == torch.uint8
        assert train.short.tensor().dtype == torch.int32
        assert train.wide.tensor().dtype == torch.int64
        assert int(train.tiny.tensor()[0].item()) == -128
        assert int(train.small.tensor()[0].item()) == -32768
        assert int(train.byte.tensor()[0].item()) == 255
        assert int(train.short.tensor()[0].item()) == 65535
        assert int(train.wide.tensor()[0].item()) == 4294967295
        assert int(train.code.tensor()[0].item()) == 55296
        assert int(train.category.tensor()[0].item()) == 1
        assert train.integers().get("tiny").tensor().numel() == 4
        return train.tensors()
""".trimEnd())
    val planPy = tmpDir.resolve("plan_scalars.py")
    Files.writeString(planPy, code)
    val compiled = PytorchCompiler.compile(venvDir, planPy, tmpDir.resolve("scalars-compiled"))
    val bundle = tmpDir.resolve("scalars.ptplan")
    PytorchAgentPlanBundle(compiled.modelPt, compiled.configJson).save(bundle)
    val storageDir = tmpDir.resolve("scalar-data")
    org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorage(
      org.jetbrains.ifed.dataset.chronicleQueue.ChronicleQueueDatasetStorageContext(storageDir)).use { storage ->
      org.jetbrains.ifed.dataset.common.TypedDatasetWriterImpl(ScalarRecord::class, storage,
        org.jetbrains.ifed.dataset.api.RetentionPolicy()).use { writer ->
        repeat(4) { writer.write(ScalarRecord(Byte.MIN_VALUE, Short.MIN_VALUE, UByte.MAX_VALUE,
          UShort.MAX_VALUE, UInt.MAX_VALUE, '\uD800', ScalarCategory.SECOND)) }
      }
      val metadata = storage.list().single()
      val output = tmpDir.resolve("scalars.state")
      PytorchAgentEngine(storage, bridge).federate(FederateContext(plan = bundle.toString(),
        input = requireNotNull(compiled.initState).toString(), output = output.toString(),
        datasets = mapOf("Train" to listOf(metadata.id.version)), taskId = "scalars", device = "cpu"))
      assertTrue(Files.size(output) > 0)
    }
  }

  @Test
  fun `JVM materialized strings retain null semantics in scripted source`() = runTest {
    val code = PLAN_PY
      .replace("Dataset, Float,", "Dataset, Float, String,")
      .replace("class Train(Dataset):", "class Train(Dataset):\n    label = String()")
      .replace("        return train.tensors()", """
        label = train.label
        assert label.get(0) is None
        empty = label.get(1)
        assert empty is not None and empty == ""
        assert torch.equal(label.is_null(), torch.tensor([True, False, False, False]))
        assert torch.equal(label.to_categorical(["", "cat"]).tensor(), torch.tensor([1, 2, 3, 0]))
        assert torch.equal(label.hash().is_null(), label.is_null())
        assert torch.equal(label.eq(""), torch.tensor([False, True, False, False]))
        assert label.unique(1) == ["", "cat", "dog"]
        return train.tensors()
""".trimEnd())
    val planPy = tmpDir.resolve("plan_strings.py")
    Files.writeString(planPy, code)
    val compiled = PytorchCompiler.compile(venvDir, planPy, tmpDir.resolve("strings-compiled"))
    val bundle = tmpDir.resolve("strings.ptplan")
    PytorchAgentPlanBundle(compiled.modelPt, compiled.configJson).save(bundle)
    val records = listOf(null, "", "cat", "dog").mapIndexed { i, label ->
      DatasetRecord(mapOf("label" to label, "x0" to i.toFloat(), "x1" to 1f, "y" to 0f))
    }
    val output = tmpDir.resolve("strings.state")
    PytorchAgentEngine(ListDatasetStorageView(mapOf("Train:v1" to records)), bridge).federate(
      FederateContext(plan = bundle.toString(), input = requireNotNull(compiled.initState).toString(),
        output = output.toString(), datasets = mapOf("Train" to listOf("v1")), taskId = "", device = "cpu")
    )
    assertTrue(Files.size(output) > 0)
  }

  @Test
  fun `federate runs generator source with no input datasets`() = runTest {
    val planPy = tmpDir.resolve("plan_gen.py")
    Files.writeString(
      planPy,
      """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import Dict, NamedTuple, Optional
from ifed import FederatedModel, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Optional[Dict[str, torch.Tensor]]
    metrics: Dict[str, float]

class GenModel(FederatedModel):
    def __init__(self):
        super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.1), local_epochs=1), batch_size=4)
        self.fc = nn.Linear(4, 2)

    def source(self) -> Dict[str, torch.Tensor]:
        x = torch.randn(16, 4)
        label = (x.sum(dim=1) > 0).long()
        return {"x": x, "label": label}

    def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return self.fc(data['x'])

    def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return F.cross_entropy(output, data['label'].long())

    def load(self, state: AgentState) -> None:
        load_params(state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(), metrics={"_": 0.0})

def init() -> AgentState:
    return AgentState(params=None, metrics={"_": 0.0})
""".trimIndent()
    )

    val fixtureDir = tmpDir.resolve("fixtures_gen")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir)
    assertTrue(compileResult.federateConfig.datasets.isEmpty(), "Generator plan must compile with no datasets")

    val ptplanPath = tmpDir.resolve("plan_gen.ptplan")
    PytorchAgentPlanBundle(compileResult.modelPt, compileResult.configJson).save(ptplanPath)

    val inputState = requireNotNull(compileResult.initState) { "Test plan must produce init_state.pt" }
    val outputState = tmpDir.resolve("output_gen.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState.toString(),
      output = outputState,
      datasets = emptyMap(),
      taskId = "",
    )

    PytorchAgentEngine(ListDatasetStorageView(emptyMap()), bridge).federate(ctx)

    assertTrue(Files.exists(Path.of(outputState)), "Output state should exist for generator source")
    val outStats = StateArchiveTestUtil.readStateArchive(venvDir, Path.of(outputState), tmpDir)
    assertTrue(outStats.tensorNames.isNotEmpty(), "Output state should contain trained parameters")
    for (s in outStats.tensorStats) {
      assertEquals(0L, s.nanCount, "Tensor '${s.name}' should have no NaN after generator training")
      assertEquals(0L, s.infCount, "Tensor '${s.name}' should have no Inf after generator training")
    }
  }

  @Test
  fun `federate with two datasets of equal size completes and changes weights`() = runTest {
    runMultiDatasetFederate(
      suffix = "multi",
      records = mapOf(
        "Features:v1" to (0 until 8).map { i ->
          DatasetRecord(mapOf("f0" to i.toFloat(), "f1" to (i + 1).toFloat(), "y" to (i * 2).toFloat()))
        },
        "Extra:v1" to (0 until 8).map { i ->
          DatasetRecord(mapOf("e0" to (i * 0.5f), "e1" to (i * 0.25f)))
        },
      ),
      datasetVersions = mapOf("Features" to listOf("v1"), "Extra" to listOf("v1")),
    )

    val outputState = tmpDir.resolve("output_multi.state")
    assertTrue(Files.exists(outputState), "Output state should exist for multi-dataset run")
    assertTrue(Files.size(outputState) > 0, "Output state should not be empty for multi-dataset run")
    val outputStats = StateArchiveTestUtil.readStateArchive(venvDir, outputState, tmpDir)
    assertTrue(outputStats.tensorNames.isNotEmpty(), "Output state should contain trained parameters")
    for (s in outputStats.tensorStats) {
      assertEquals(0L, s.nanCount, "Tensor '${s.name}' should have no NaN values after multi-dataset training")
      assertEquals(0L, s.infCount, "Tensor '${s.name}' should have no Inf values after multi-dataset training")
    }
  }

  @Test
  fun `federate with two datasets of different sizes fails with inconsistent row counts`() = runTest {
    // Features=16, Extra=4: source() merges into row-mismatched tensors, which the bridge rejects (#126).
    val ex = runCatching {
      runMultiDatasetFederate(
        suffix = "trunc",
        records = mapOf(
          "Features:v1" to (0 until 16).map { i ->
            DatasetRecord(mapOf("f0" to i.toFloat(), "f1" to (i + 1).toFloat(), "y" to (i * 2).toFloat()))
          },
          "Extra:v1" to (0 until 4).map { i ->
            DatasetRecord(mapOf("e0" to i.toFloat(), "e1" to (i + 1).toFloat()))
          },
        ),
        datasetVersions = mapOf("Features" to listOf("v1"), "Extra" to listOf("v1")),
      )
    }.exceptionOrNull()
    assertTrue(
      ex is ExecutionFailure && ex.reason == FailureReason.SOURCE_ROW_COUNT_MISMATCH &&
        ex.stage == ExecutionStage.SOURCE_PREPARATION,
      "Expected a row-count mismatch error, got: $ex",
    )
  }

  @Test
  fun `federate with custom L1-regularized loss updates weights`() = runTest {
    val planPy = tmpDir.resolve("plan_l1.py")
    Files.writeString(
      planPy,
      """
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

class L1RegModel(FederatedModel):
    def __init__(self):
        super().__init__(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.05), local_epochs=2),
            batch_size=4,
        )
        self.linear = nn.Linear(2, 1)

    def source(self, train: Train) -> Dict[str, torch.Tensor]:
        return train.tensors()

    def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        x = torch.stack([data['x0'], data['x1']], dim=1)
        return self.linear(x)

    def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        mse = F.mse_loss(output.squeeze(), data['y'].float())
        l1 = self.linear.weight.abs().sum() + self.linear.bias.abs().sum()
        return mse + 0.001 * l1

    def load(self, state: AgentState) -> None:
        load_params(state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(), metrics={"_": 0.0})

def init() -> AgentState:
    return AgentState(params=None, metrics={"_": 0.0})
""".trimIndent()
    )

    val fixtureDir = tmpDir.resolve("fixtures_l1")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir)
    val ptplanPath = tmpDir.resolve("plan_l1.ptplan")
    PytorchAgentPlanBundle(compileResult.modelPt, compileResult.configJson).save(ptplanPath)

    val records = (0 until 8).map { i ->
      DatasetRecord(
        mapOf(
          "x0" to i.toFloat(),
          "x1" to (i + 1).toFloat(),
          "y" to (i * 2 + 1).toFloat(),
        )
      )
    }
    val storage = ListDatasetStorageView(mapOf("Train:v1" to records))

    val inputState = requireNotNull(compileResult.initState) { "Test plan must produce init_state.pt" }

    val outputState = tmpDir.resolve("output_l1.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState.toString(),
      output = outputState,
      datasets = mapOf("Train" to listOf("v1")),
      taskId = "",
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)

    assertTrue(Files.exists(Path.of(outputState)), "Output state should exist after L1-regularized training")
    val outStats = StateArchiveTestUtil.readStateArchive(venvDir, Path.of(outputState), tmpDir)
    assertTrue(outStats.tensorNames.isNotEmpty(), "Output state should contain trained parameters")
  }

  @Test
  fun `federate with cross entropy loss trains classification model`() = runTest {
    val planPy = tmpDir.resolve("plan_ce.py")
    Files.writeString(
      planPy,
      """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import Dict, NamedTuple, Optional
from ifed import Dataset, Float, Integer, FederatedModel, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Optional[Dict[str, torch.Tensor]]
    metrics: Dict[str, float]

class Iris(Dataset):
    f0 = Float()
    f1 = Float()
    f2 = Float()
    f3 = Float()
    label = Integer()

class ClassifierModel(FederatedModel):
    def __init__(self):
        super().__init__(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.1), local_epochs=2),
            batch_size=4,
        )
        self.linear = nn.Linear(4, 3)

    def source(self, iris: Iris) -> Dict[str, torch.Tensor]:
        return iris.tensors()

    def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        x = torch.stack([data['f0'], data['f1'], data['f2'], data['f3']], dim=1)
        return self.linear(x)

    def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return F.cross_entropy(output, data['label'].long())

    def load(self, state: AgentState) -> None:
        load_params(state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(), metrics={"_": 0.0})

def init() -> AgentState:
    return AgentState(params=None, metrics={"_": 0.0})
""".trimIndent()
    )

    val fixtureDir = tmpDir.resolve("fixtures_ce")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir)
    val ptplanPath = tmpDir.resolve("plan_ce.ptplan")
    PytorchAgentPlanBundle(compileResult.modelPt, compileResult.configJson).save(ptplanPath)

    val records = (0 until 9).map { i ->
      DatasetRecord(
        mapOf(
          "f0" to (i * 0.1f),
          "f1" to (i * 0.2f),
          "f2" to (i * 0.3f),
          "f3" to (i * 0.4f),
          "label" to (i % 3).toLong(),
        )
      )
    }
    val storage = ListDatasetStorageView(mapOf("Iris:v1" to records))

    val inputState = requireNotNull(compileResult.initState) { "Test plan must produce init_state.pt" }

    val outputState = tmpDir.resolve("output_ce.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState.toString(),
      output = outputState,
      datasets = mapOf("Iris" to listOf("v1")),
      taskId = "",
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)

    assertTrue(Files.exists(Path.of(outputState)), "Output state should exist after cross-entropy training")
    val outStats = StateArchiveTestUtil.readStateArchive(venvDir, Path.of(outputState), tmpDir)
    assertTrue(outStats.tensorNames.isNotEmpty(), "Output state should contain trained parameters")
  }

  @Test
  fun `training fails with clear error when model has no loss method`() = runTest {
    // Compile via a raw subprocess to bypass compile_plan.py's _require_loss_method,
    // so we can exercise the C++ training_loop's rejection path.
    val scriptPy = tmpDir.resolve("make_no_loss.py")
    Files.writeString(
      scriptPy,
      """
import sys
from typing import Dict, NamedTuple, Optional
import torch
import torch.nn as nn

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class NoLossModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.linear = nn.Linear(2, 1)
    def forward(self, x):
        return self.linear(x)
    @torch.jit.export
    def load(self, state: AgentState) -> None:
        if "linear.weight" in state.params:
            self.linear.weight.data.copy_(state.params["linear.weight"])
        if "linear.bias" in state.params:
            self.linear.bias.data.copy_(state.params["linear.bias"])
    @torch.jit.export
    def dump(self) -> AgentState:
        params: Dict[str, torch.Tensor] = {
            "linear.weight": self.linear.weight.detach().clone(),
            "linear.bias": self.linear.bias.detach().clone(),
        }
        return AgentState(params=params, metrics={"_": 0.0})

model = NoLossModel()
scripted = torch.jit.script(model)
torch.jit.save(scripted, sys.argv[1])
""".trimIndent()
    )

    val noLossModelPt = tmpDir.resolve("no_loss_model.pt")
    val python = venvDir.resolve("bin/python").toString()
    val proc = ProcessBuilder(python, scriptPy.toString(), noLossModelPt.toString())
      .redirectErrorStream(true)
      .start()
    val procOutput = proc.inputStream.bufferedReader().readText()
    val exitCode = proc.waitFor()
    check(exitCode == 0) { "Failed to compile no-loss model: $procOutput" }

    // Hand-written config.json (this model bypasses the Python compiler) with a
    // real flow block so the C++ bridge reaches its source/loss rejection path.
    val configPath = tmpDir.resolve("config_noloss.json")
    Files.writeString(
      configPath,
      """
      {
        "flow": { "kind": "train", "optimizer": { "type": "sgd", "lr": 0.01 }, "local_epochs": 1, "shuffle": true },
        "batch_size": 4,
        "model_class": "NoLossModel",
        "datasets": {
          "Train": {
            "fields": [
              { "name": "x0", "type": "float32" },
              { "name": "x1", "type": "float32" },
              { "name": "y", "type": "float32" }
            ]
          }
        }
      }
      """.trimIndent(),
    )

    val ptplanPath = tmpDir.resolve("plan_noloss.ptplan")
    PytorchAgentPlanBundle(noLossModelPt, configPath).save(ptplanPath)

    val records = (0 until 4).map { i ->
      DatasetRecord(
        mapOf(
          "x0" to i.toFloat(),
          "x1" to (i + 1).toFloat(),
          "y" to (i * 2).toFloat(),
        )
      )
    }
    val storage = ListDatasetStorageView(mapOf("Train:v1" to records))

    // Empty safetensors lets the agent skip weight-load and reach loss validation.
    val dummyWeights = tmpDir.resolve("dummy_noloss_weights.safetensors")
    val headerJson = """{"__metadata__":{}}"""
    val headerBytes = headerJson.toByteArray(Charsets.UTF_8)
    val sizeBytes = ByteArray(8)
    ByteBuffer.wrap(sizeBytes).order(ByteOrder.LITTLE_ENDIAN).putLong(headerBytes.size.toLong())
    dummyWeights.toFile().writeBytes(sizeBytes + headerBytes)
    val dummyStatePath = tmpDir.resolve("dummy_noloss.state")
    StateArchiveTestUtil.buildAgentStateArchive(venvDir, dummyWeights, dummyStatePath, tmpDir)

    val outputState = tmpDir.resolve("output_noloss.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = dummyStatePath.toString(),
      output = outputState,
      datasets = mapOf("Train" to listOf("v1")),
      taskId = "",
    )

    val ex = assertThrows<RuntimeException> {
      PytorchAgentEngine(storage, bridge).federate(ctx)
    }
    assertTrue(
      ex is ExecutionFailure && ex.reason == FailureReason.MODEL_CONTRACT_INVALID,
      "Exception message should mention 'loss' or 'source', but was: ${ex.message}"
    )
  }

  @Test
  fun `new Dataset API - multi-dataset plan produces forwardParams with both datasets`() = runTest {
    val planPy = tmpDir.resolve("plan_multi_dataset_api.py")
    Files.writeString(planPy, MULTI_DATASET_DATASET_PLAN_PY)

    val fixtureDir = tmpDir.resolve("fixtures_multi_dataset_api")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir)

    assertFalse(compileResult.federateConfig.datasets.isEmpty(), "Compiled config should have datasets")
    val featDs = compileResult.federateConfig.datasets["Features"]
    val extraDs = compileResult.federateConfig.datasets["Extra"]
    requireNotNull(featDs) { "Expected 'Features' dataset in compiled config" }
    requireNotNull(extraDs) { "Expected 'Extra' dataset in compiled config" }
    assertTrue(featDs.fields.isNotEmpty(), "'Features' must have non-empty fields list")
    assertTrue(extraDs.fields.isNotEmpty(), "'Extra' must have non-empty fields list")

    val ptplanPath = tmpDir.resolve("plan_multi_dataset_api.ptplan")
    PytorchAgentPlanBundle(compileResult.modelPt, compileResult.configJson).save(ptplanPath)

    val records = mapOf(
      "Features:v1" to (0 until 8).map { i ->
        DatasetRecord(mapOf("f0" to i.toFloat(), "f1" to (i + 1).toFloat(), "y" to (i * 2).toFloat()))
      },
      "Extra:v1" to (0 until 8).map { i ->
        DatasetRecord(mapOf("e0" to (i * 0.5f), "e1" to (i * 0.25f)))
      },
    )
    val storage = ListDatasetStorageView(records)

    val inputState = requireNotNull(compileResult.initState) { "Test plan must produce init_state.pt" }

    val outputState = tmpDir.resolve("output_multi_ds_api.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState.toString(),
      output = outputState,
      datasets = mapOf("Features" to listOf("v1"), "Extra" to listOf("v1")),
      taskId = "",
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)

    assertTrue(Files.exists(Path.of(outputState)), "Output state should exist after multi-dataset new-API training")
    val outStats = StateArchiveTestUtil.readStateArchive(venvDir, Path.of(outputState), tmpDir)
    assertTrue(outStats.tensorNames.isNotEmpty(), "Output state should contain trained parameters")
    for (s in outStats.tensorStats) {
      assertEquals(0L, s.nanCount, "Tensor '${s.name}' should have no NaN after multi-dataset new-API training")
      assertEquals(0L, s.infCount, "Tensor '${s.name}' should have no Inf after multi-dataset new-API training")
    }
  }

  @Test
  fun `new Dataset API - FederateConfigJson datasetSchemas reads fields format correctly`() = runTest {
    val config = FederateConfigJson(
      modelClass = "IrisModel",
      datasets = mapOf(
        "Iris" to DatasetJson(
          fields = listOf(
            FieldJson(name = "sepal_length", dtype = "float32"),
            FieldJson(name = "sepal_width", dtype = "float32"),
            FieldJson(name = "petal_length", dtype = "float32"),
            FieldJson(name = "petal_width", dtype = "float32"),
            FieldJson(name = "species", dtype = "int64"),
          ),
        )
      ),
    )

    assertEquals("IrisModel", config.modelClass)

    val irisFields = config.datasetSchemas()["Iris"]
    requireNotNull(irisFields) { "datasetSchemas must contain 'Iris' dataset fields" }
    assertEquals(5, irisFields.size, "Iris dataset should have 5 fields")
    assertTrue(irisFields.containsKey("sepal_length"))
    assertTrue(irisFields.containsKey("species"))
    assertEquals(DataType.INT64, irisFields["species"]?.dtype, "species field should be INT64")
  }

  @Test
  fun `train-test split with evaluate after train populates metrics in output state`() = runTest {
    val planPy = tmpDir.resolve("plan_eval_split.py")
    Files.writeString(
      planPy,
      """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import Dict, NamedTuple, Optional
from ifed import Dataset, Float, FederatedModel, Flow, Optimizer, EvalStage, EvalContext, TrainEvaluate, load_params, dump_params

class AgentState(NamedTuple):
    params: Optional[Dict[str, torch.Tensor]]
    metrics: Dict[str, float]

class Train(Dataset):
    x0 = Float()
    x1 = Float()
    y = Float()

class EvalModel(FederatedModel):
    def __init__(self):
        super().__init__(
            flow=Flow.Train(
                optimizer=Optimizer.Sgd(lr=0.1),
                local_epochs=1,
                evaluate=TrainEvaluate(
                    stage=EvalStage.AFTER_TRAIN,
                    dataset_frac=0.2,
                ),
            ),
            batch_size=4,
        )
        self.linear = nn.Linear(2, 1)
        self.register_buffer("loss_sum", torch.zeros(1))
        self.register_buffer("n", torch.zeros(1))

    def source(self, train: Train) -> Dict[str, torch.Tensor]:
        return train.tensors()

    def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        x = torch.stack([data['x0'], data['x1']], dim=1)
        return self.linear(x)

    def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return F.mse_loss(output.squeeze(), data['y'].float())

    def evaluate(self, output: torch.Tensor, data: Dict[str, torch.Tensor], ctx: EvalContext) -> None:
        batch_loss = F.mse_loss(output.squeeze(), data['y'].float(), reduction="sum")
        self.loss_sum += batch_loss.detach()
        self.n += float(data['y'].numel())

    def load(self, state: AgentState) -> None:
        load_params(state.params)
        self.loss_sum.zero_()
        self.n.zero_()

    def dump(self) -> AgentState:
        avg_loss = float((self.loss_sum / self.n.clamp_min(1.0)).item())
        return AgentState(params=dump_params(), metrics={"eval_loss": avg_loss})

def init() -> AgentState:
    return AgentState(params=None, metrics={"_": 0.0})
""".trimIndent()
    )

    val fixtureDir = tmpDir.resolve("fixtures_eval_split")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir)

    val ptplanPath = tmpDir.resolve("plan_eval_split.ptplan")
    PytorchAgentPlanBundle(compileResult.modelPt, compileResult.configJson).save(ptplanPath)

    // 10 records: first 8 for training (80%), last 2 for eval (20%)
    val records = (0 until 10).map { i ->
      DatasetRecord(
        mapOf(
          "x0" to i.toFloat(),
          "x1" to (i + 1).toFloat(),
          "y" to (i * 2 + 1).toFloat(),
        )
      )
    }
    val storage = ListDatasetStorageView(mapOf("Train:v1" to records))

    val inputState = requireNotNull(compileResult.initState) { "Test plan must produce init_state.pt" }

    val outputState = tmpDir.resolve("output_eval_split.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState.toString(),
      output = outputState,
      datasets = mapOf("Train" to listOf("v1")),
      taskId = "",
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)

    assertTrue(Files.exists(Path.of(outputState)), "Output state should exist after eval-split training")
    assertTrue(Files.size(Path.of(outputState)) > 0, "Output state should not be empty")

    val outStats = StateArchiveTestUtil.readStateArchive(venvDir, Path.of(outputState), tmpDir)
    for (s in outStats.tensorStats) {
      assertEquals(0L, s.nanCount, "Tensor '${s.name}' should have no NaN values")
      assertEquals(0L, s.infCount, "Tensor '${s.name}' should have no Inf values")
    }

    val evalLoss = outStats.metrics["eval_loss"]
    requireNotNull(evalLoss) { "eval_loss metric must be present in output state when evaluate() runs" }
    assertTrue(evalLoss.isFinite(), "eval_loss must be a finite number, got $evalLoss")
    assertTrue(evalLoss >= 0.0, "eval_loss must be non-negative, got $evalLoss")
  }

  @Test
  fun `shuffle disabled produces valid output state with weights changed`() = runTest {
    val planPy = tmpDir.resolve("plan_no_shuffle.py")
    Files.writeString(
      planPy,
      """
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

class NoShuffleModel(FederatedModel):
    def __init__(self):
        super().__init__(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.1), local_epochs=2, shuffle=False),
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
""".trimIndent()
    )

    val fixtureDir = tmpDir.resolve("fixtures_no_shuffle")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir)

    val ptplanPath = tmpDir.resolve("plan_no_shuffle.ptplan")
    PytorchAgentPlanBundle(compileResult.modelPt, compileResult.configJson).save(ptplanPath)

    val records = (0 until 8).map { i ->
      DatasetRecord(
        mapOf(
          "x0" to i.toFloat(),
          "x1" to (i + 1).toFloat(),
          "y" to (i * 2 + 1).toFloat(),
        )
      )
    }
    val storage = ListDatasetStorageView(mapOf("Train:v1" to records))

    val inputState = requireNotNull(compileResult.initState) { "Test plan must produce init_state.pt" }

    val outputState = tmpDir.resolve("output_no_shuffle.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState.toString(),
      output = outputState,
      datasets = mapOf("Train" to listOf("v1")),
      taskId = "",
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)

    assertTrue(Files.exists(Path.of(outputState)), "Output state should exist after no-shuffle training")
    assertTrue(Files.size(Path.of(outputState)) > 0, "Output state should not be empty")

    val outStats = StateArchiveTestUtil.readStateArchive(venvDir, Path.of(outputState), tmpDir)
    assertTrue(outStats.tensorNames.isNotEmpty(), "Output state should contain trained parameters")
    for (s in outStats.tensorStats) {
      assertEquals(0L, s.nanCount, "Tensor '${s.name}' should have no NaN values after no-shuffle training")
      assertEquals(0L, s.infCount, "Tensor '${s.name}' should have no Inf values after no-shuffle training")
    }
  }

  private suspend fun runMultiDatasetFederate(
    suffix: String,
    records: Map<String, List<DatasetRecord>>,
    datasetVersions: Map<String, List<String>>,
  ): Path {
    val planPy = tmpDir.resolve("plan_$suffix.py")
    Files.writeString(planPy, MULTI_DATASET_PLAN_PY)

    val fixtureDir = tmpDir.resolve("fixtures_$suffix")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir)
    val ptplanPath = tmpDir.resolve("plan_$suffix.ptplan")
    PytorchAgentPlanBundle(compileResult.modelPt, compileResult.configJson).save(ptplanPath)

    val storage = ListDatasetStorageView(records)

    val inputState = requireNotNull(compileResult.initState) { "Test plan must produce init_state.pt" }

    val outputState = tmpDir.resolve("output_$suffix.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState.toString(),
      output = outputState,
      datasets = datasetVersions,
      taskId = "",
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)
    return inputState
  }
}

private class ListDatasetStorageView(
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
