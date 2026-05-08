package org.jetbrains.ifed.engine.pytorch.agent

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetReader
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.DatasetStorageView
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.pytorch.common.PytorchAgentPlanBundle
import org.jetbrains.ifed.engine.pytorch.common.PytorchCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RLAgentEngineTest {
  companion object {
    val venvDir: Path = Path.of(requireNotNull(System.getProperty("pytorch.test.venv")))

    val bridge: LibtorchBridge by lazy {
      val bridgePath = Path.of(requireNotNull(System.getProperty("pytorch.agent.bridge.path")))
      runBlocking { LibtorchBridge.create(bridgePath) }
    }

    // ref_model is frozen via requires_grad_(False); the AST helper rewriter
    // must elide its params from dump() so they never reach the output archive.
    private const val FROZEN_REF_PLAN_PY = """
import torch
import torch.nn as nn
import torch.nn.functional as F
from dataclasses import dataclass
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Train(Dataset):
    x0 = field(float)
    x1 = field(float)
    y = field(float)

class FrozenRefModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.policy = nn.Linear(2, 1)
        self.ref_model = nn.Linear(2, 1)
        self.ref_model.requires_grad_(False)

    def forward(self, data: Train) -> torch.Tensor:
        x = torch.stack([data.x0, data.x1], dim=1)
        return self.policy(x)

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

    // preprocess() depends on a trainable value_head; the cache test stays
    // deterministic only because the head is tiny and 1 epoch over 8 records
    // doesn't appreciably change it. preprocess_cache=true is opt-in: the
    // user promises stable preprocess output (typically a frozen ref model).
    private const val PPO_PLAN_PY = """
import torch
import torch.nn as nn
import torch.nn.functional as F
from dataclasses import dataclass
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Experience(Dataset):
    x = field(float)
    r = field(float)

@dataclass
class Ctx:
    adv: torch.Tensor

class PPOModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.policy = nn.Linear(1, 1)
        self.value_head = nn.Linear(1, 1)

    def forward(self, data: Experience) -> torch.Tensor:
        return self.policy(data.x.unsqueeze(1)).squeeze(1)

    def preprocess(self, data: Experience) -> Ctx:
        v = self.value_head(data.x.unsqueeze(1)).squeeze(1)
        return Ctx(adv=data.r - v)

    def loss(self, output: torch.Tensor, ctx: Ctx, data: Experience) -> torch.Tensor:
        return F.mse_loss(output, ctx.adv)

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1),
            batch_size=4,
        )
"""

    // Loss drives w → 1.0 only if data and ctx stay row-synchronous; a broken
    // shuffle would converge to ~0 (zero-mean x) instead.
    private const val SYNC_SHUFFLE_PLAN_PY = """
import torch
import torch.nn as nn
import torch.nn.functional as F
from dataclasses import dataclass
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Pair(Dataset):
    x = field(float)

@dataclass
class Ctx:
    x_target: torch.Tensor

class SyncModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.policy = nn.Linear(1, 1, bias=False)

    def forward(self, data: Pair) -> torch.Tensor:
        return self.policy(data.x.unsqueeze(1)).squeeze(1)

    def preprocess(self, data: Pair) -> Ctx:
        return Ctx(x_target=data.x)

    def loss(self, output: torch.Tensor, ctx: Ctx, data: Pair) -> torch.Tensor:
        return F.mse_loss(output, ctx.x_target)

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.02), local_epochs=10),
            batch_size=4,
        )
"""

    private const val SUPERVISED_PLAN_PY = """
import torch
import torch.nn as nn
import torch.nn.functional as F
from dataclasses import dataclass
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Train(Dataset):
    x = field(float)
    y = field(float)

class SupModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.linear = nn.Linear(1, 1)

    def forward(self, data: Train) -> torch.Tensor:
        return self.linear(data.x.unsqueeze(1)).squeeze(1)

    def loss(self, output: torch.Tensor, data: Train) -> torch.Tensor:
        return F.mse_loss(output, data.y)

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
  }

  @TempDir
  lateinit var tmpDir: Path

  @Test
  @Timeout(value = 3, unit = TimeUnit.MINUTES)
  fun `frozen ref_model params excluded from output safetensors`() = runTest {
    val planPy = tmpDir.resolve("plan_frozen_ref.py")
    Files.writeString(planPy, FROZEN_REF_PLAN_PY)

    val fixtureDir = tmpDir.resolve("fixtures_frozen_ref")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir, exportWeights = true, extractConfig = true)
    val config = requireNotNull(compileResult.federateConfig) { "extractConfig=true must produce federateConfig" }
    val ptplanPath = tmpDir.resolve("plan_frozen_ref.ptplan")
    PytorchAgentPlanBundle(fixtureDir.resolve("model.pt"), config).save(ptplanPath)

    val records = (0 until 8).map { i ->
      DatasetRecord(
        mapOf(
          "x0" to i.toFloat(),
          "x1" to (i + 1).toFloat(),
          "y" to (i * 2).toFloat(),
        )
      )
    }
    val storage = RLListDatasetStorageView(mapOf("Train:v1" to records))

    val inputWeightsFile = fixtureDir.resolve("input_weights.safetensors")
    val inputState = tmpDir.resolve("input_frozen_ref.state")
    StateArchiveTestUtil.buildAgentStateArchive(venvDir, inputWeightsFile, inputState, tmpDir)

    val outputState = tmpDir.resolve("output_frozen_ref.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState.toString(),
      output = outputState,
      datasets = mapOf("Train" to listOf("v1")),
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)

    assertTrue(Files.exists(Path.of(outputState)), "Output state should exist after frozen-ref training")
    val outStats = StateArchiveTestUtil.readStateArchive(venvDir, Path.of(outputState), tmpDir)
    val outputNames = outStats.tensorNames.toSet()

    assertTrue(
      outputNames.any { it.startsWith("policy.") },
      "Output state must contain 'policy.*' tensors; got: $outputNames",
    )
    // ref_model.* is elided at compile time by the AST rewriter.
    assertFalse(
      outputNames.any { it.startsWith("ref_model.") },
      "Output state must NOT contain 'ref_model.*' tensors (frozen); got: $outputNames",
    )
  }

  @Test
  @Timeout(value = 3, unit = TimeUnit.MINUTES)
  fun `preprocess runs and training completes with 3-arg loss`() = runTest {
    val setup = runPpoPipeline(
      suffix = "ppo_basic",
      numRecords = 8,
      planSource = PPO_PLAN_PY,
      cacheDir = null,
    )

    assertTrue(setup.config.hasContext, "compile_plan.py must emit has_context=true for PPO plan")
    assertEquals(listOf("Experience"), setup.config.preprocessParams)

    val outStats = StateArchiveTestUtil.readStateArchive(venvDir, Path.of(setup.outputState), tmpDir)
    val inStats = StateArchiveTestUtil.readStateArchive(venvDir, setup.inputStatePath, tmpDir)
    val inH = inStats.tensorStats.associate { it.name to it.sha256 }
    val outH = outStats.tensorStats.associate { it.name to it.sha256 }
    assertTrue(
      inH.any { (k, v) -> outH[k] != v },
      "Policy weights must change after PPO training",
    )
    for (s in outStats.tensorStats) {
      assertEquals(0L, s.nanCount, "Tensor '${s.name}' should have no NaN after PPO training")
      assertEquals(0L, s.infCount, "Tensor '${s.name}' should have no Inf after PPO training")
    }
  }

  @Test
  @Timeout(value = 3, unit = TimeUnit.MINUTES)
  fun `preprocess chunks correctly when dataset larger than batch`() = runTest {
    val setup = runPpoPipeline(
      suffix = "ppo_chunked",
      numRecords = 32,
      planSource = PPO_PLAN_PY,
      cacheDir = null,
    )

    assertTrue(setup.config.hasContext)

    val outStats = StateArchiveTestUtil.readStateArchive(venvDir, Path.of(setup.outputState), tmpDir)
    for (s in outStats.tensorStats) {
      assertEquals(0L, s.nanCount, "Tensor '${s.name}' should have no NaN after chunked preprocess")
      assertEquals(0L, s.infCount, "Tensor '${s.name}' should have no Inf after chunked preprocess")
    }
    val inStats = StateArchiveTestUtil.readStateArchive(venvDir, setup.inputStatePath, tmpDir)
    val inH = inStats.tensorStats.associate { it.name to it.sha256 }
    val outH = outStats.tensorStats.associate { it.name to it.sha256 }
    assertTrue(
      inH.any { (k, v) -> outH[k] != v },
      "Weights must change after chunked preprocess — confirms at least one training step ran",
    )
  }

  @Test
  @Timeout(value = 3, unit = TimeUnit.MINUTES)
  fun `data and context stay row-synchronous under shuffling`() = runTest {
    val planPy = tmpDir.resolve("plan_sync.py")
    Files.writeString(planPy, SYNC_SHUFFLE_PLAN_PY)

    val fixtureDir = tmpDir.resolve("fixtures_sync")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir, exportWeights = true, extractConfig = true)
    val config = requireNotNull(compileResult.federateConfig)
    assertTrue(config.hasContext, "Sync-shuffle plan must emit has_context=true")

    val ptplanPath = tmpDir.resolve("plan_sync.ptplan")
    PytorchAgentPlanBundle(fixtureDir.resolve("model.pt"), config).save(ptplanPath)

    // Zero-mean x: synchronized shuffle drives w → 1.0; desync would land near 0.
    val records = (0 until 16).map { i ->
      DatasetRecord(mapOf("x" to (i - 7.5f) * 0.5f))
    }
    val storage = RLListDatasetStorageView(mapOf("Pair:v1" to records))

    val inputWeightsFile = fixtureDir.resolve("input_weights.safetensors")
    val inputState = tmpDir.resolve("input_sync.state")
    StateArchiveTestUtil.buildAgentStateArchive(venvDir, inputWeightsFile, inputState, tmpDir)

    val outputState = tmpDir.resolve("output_sync.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState.toString(),
      output = outputState,
      datasets = mapOf("Pair" to listOf("v1")),
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)

    val outStats = StateArchiveTestUtil.readStateArchive(venvDir, Path.of(outputState), tmpDir)
    for (s in outStats.tensorStats) {
      assertEquals(0L, s.nanCount, "Tensor '${s.name}' should have no NaN under sync shuffle")
      assertEquals(0L, s.infCount, "Tensor '${s.name}' should have no Inf under sync shuffle")
    }
    // Read the single weight and assert convergence toward 1.0.
    val weight = readSingleWeightFromArchive(Path.of(outputState), "policy.weight")
    assertTrue(
      Math.abs(weight - 1.0f) < 0.3f,
      "policy.weight should converge toward 1.0 under synchronized shuffling; got: $weight",
    )
  }

  // Test 4: preprocess_cache works across iterations. Run federate twice with
  // the SAME cache directory; expect the context cache file to be written on
  // the first call (preprocess computed) and to be left untouched (mtime
  // unchanged) on the second call — proving the C++ side loaded from disk.
  @Test
  @Timeout(value = 3, unit = TimeUnit.MINUTES)
  fun `preprocess_cache avoids recomputation across iterations`() = runTest {
    val cacheDir = tmpDir.resolve("ppo_cache")
    Files.createDirectories(cacheDir)

    // Opt into caching by overriding the compiled config's preprocess_cache.
    val setup1 = runPpoPipeline(
      suffix = "ppo_cache_1",
      numRecords = 8,
      planSource = PPO_PLAN_PY,
      cacheDir = cacheDir,
      preprocessCacheOverride = true,
      outputSuffix = "it1",
    )

    val cacheFile = cacheDir.resolve("context_cache.safetensors")
    assertTrue(
      Files.exists(cacheFile),
      "context_cache.safetensors must be written on first iteration when preprocess_cache=true",
    )
    val mtime1: FileTime = Files.getLastModifiedTime(cacheFile)
    val size1 = Files.size(cacheFile)
    assertTrue(size1 > 0, "Cache file must be non-empty")

    // Sleep > 1s so any rewrite produces a distinct mtime on second-resolution FS.
    Thread.sleep(1500)

    val setup2 = runPpoPipeline(
      suffix = "ppo_cache_2",
      numRecords = 8,
      planSource = PPO_PLAN_PY,
      cacheDir = cacheDir,
      preprocessCacheOverride = true,
      reuseFixture = setup1.fixtureDir, // same compiled plan → same cache key
      outputSuffix = "it2",
    )

    val mtime2: FileTime = Files.getLastModifiedTime(cacheFile)
    val size2 = Files.size(cacheFile)

    assertEquals(
      size1, size2,
      "Cache file size should not change between iterations when preprocess is reused",
    )
    assertEquals(
      mtime1, mtime2,
      "Cache file modification time must be unchanged on iteration 2 (preprocess skipped)",
    )
    // The second iteration must still produce a valid output state.
    assertTrue(Files.exists(Path.of(setup2.outputState)))
  }

  // Multi-iteration lifecycle: iter 2 input = iter 1 output. The frozen
  // ref_model makes preprocess output stable so the cache stays valid across
  // iterations. Evidence: cache file mtime is unchanged after iter 2.
  @Test
  @Timeout(value = 3, unit = TimeUnit.MINUTES)
  fun `preprocess cache survives across federated iterations`() = runTest {
    val drpoPlanSource = """
import torch
import torch.nn as nn
import torch.nn.functional as F
from dataclasses import dataclass
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class RLExperience(Dataset):
    x = field(float)
    r = field(float)

@dataclass
class DRPOCtx:
    ref_logit: torch.Tensor

class DRPOModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.policy = nn.Linear(1, 1)
        self.ref_model = nn.Linear(1, 1)
        self.ref_model.requires_grad_(False)

    def forward(self, data: RLExperience) -> torch.Tensor:
        return self.policy(data.x.unsqueeze(1)).squeeze(1)

    def preprocess(self, data: RLExperience) -> DRPOCtx:
        return DRPOCtx(ref_logit=self.ref_model(data.x.unsqueeze(1)).squeeze(1))

    def loss(self, output: torch.Tensor, ctx: DRPOCtx, data: RLExperience) -> torch.Tensor:
        kl = (output - ctx.ref_logit).abs().mean()
        reward_loss = F.mse_loss(output, data.r.float())
        return reward_loss + 0.01 * kl

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.05), local_epochs=1),
            batch_size=4,
            preprocess_cache=True,
        )
"""
    val planPy = tmpDir.resolve("plan_drpo_lifecycle.py")
    Files.writeString(planPy, drpoPlanSource)

    val fixtureDir = tmpDir.resolve("fixtures_drpo_lifecycle")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir, exportWeights = true, extractConfig = true)
    val rawConfig = requireNotNull(compileResult.federateConfig)

    assertTrue(rawConfig.hasContext, "DRPO plan must compile with has_context=true")
    assertTrue(rawConfig.preprocessCache, "DRPO plan must compile with preprocess_cache=true")

    val records = (0 until 8).map { i ->
      DatasetRecord(mapOf("x" to (i + 1).toFloat() * 0.1f, "r" to (i + 1).toFloat() * 0.05f))
    }
    val storage = RLListDatasetStorageView(mapOf("RLExperience:v1" to records))

    val cacheDir = tmpDir.resolve("drpo_lifecycle_cache")
    Files.createDirectories(cacheDir)
    val cacheFile = cacheDir.resolve("context_cache.safetensors")

    val ptplanPath1 = tmpDir.resolve("plan_drpo_it1.ptplan")
    PytorchAgentPlanBundle(fixtureDir.resolve("model.pt"), rawConfig).save(ptplanPath1)

    val inputWeightsFile = fixtureDir.resolve("input_weights.safetensors")
    val inputState1Path = tmpDir.resolve("input_drpo_it1.state")
    StateArchiveTestUtil.buildAgentStateArchive(venvDir, inputWeightsFile, inputState1Path, tmpDir)
    val inputState1 = inputState1Path.toString()

    val outputState1 = tmpDir.resolve("output_drpo_it1.state").toString()
    PytorchAgentEngine(storage, bridge, cacheDir = cacheDir).federate(
      FederateContext(
        plan = ptplanPath1.toString(),
        input = inputState1,
        output = outputState1,
        datasets = mapOf("RLExperience" to listOf("v1")),
      )
    )

    assertTrue(Files.exists(Path.of(outputState1)), "Iter 1 must produce an output state")
    assertTrue(
      Files.exists(cacheFile),
      "context_cache.safetensors must be written after iter 1 (cache miss -> preprocess ran)",
    )
    val mtime1: FileTime = Files.getLastModifiedTime(cacheFile)
    val size1 = Files.size(cacheFile)
    assertTrue(size1 > 0, "Cache file must be non-empty after iter 1")

    // Sleep > 1s so any rewrite produces a distinct mtime on HFS+.
    Thread.sleep(1500)

    // Iter 2 input = iter 1 output; cache must still be reused.
    val ptplanPath2 = tmpDir.resolve("plan_drpo_it2.ptplan")
    PytorchAgentPlanBundle(fixtureDir.resolve("model.pt"), rawConfig).save(ptplanPath2)

    val outputState2 = tmpDir.resolve("output_drpo_it2.state").toString()
    PytorchAgentEngine(storage, bridge, cacheDir = cacheDir).federate(
      FederateContext(
        plan = ptplanPath2.toString(),
        input = outputState1,
        output = outputState2,
        datasets = mapOf("RLExperience" to listOf("v1")),
      )
    )

    assertTrue(Files.exists(Path.of(outputState2)), "Iter 2 must produce an output state")

    val mtime2: FileTime = Files.getLastModifiedTime(cacheFile)
    val size2 = Files.size(cacheFile)

    assertEquals(
      mtime1, mtime2,
      "Cache mtime must be unchanged after iter 2: preprocess must have been skipped (cache hit)",
    )
    assertEquals(
      size1, size2,
      "Cache file size must be unchanged after iter 2 (same dataset, same context dimensions)",
    )

    val iter2Stats = StateArchiveTestUtil.readStateArchive(venvDir, Path.of(outputState2), tmpDir)
    val iter2Names = iter2Stats.tensorNames.toSet()

    assertTrue(
      iter2Names.any { it.startsWith("policy.") },
      "Iter 2 output must contain policy.* tensors; got: $iter2Names",
    )
    assertFalse(
      iter2Names.any { it.startsWith("ref_model.") },
      "Iter 2 output must NOT contain ref_model.* tensors (frozen, compile-time elided); got: $iter2Names",
    )

    val origStats = StateArchiveTestUtil.readStateArchive(venvDir, inputState1Path, tmpDir)
    val origH = origStats.tensorStats.associate { it.name to it.sha256 }
    val iter2H = iter2Stats.tensorStats.associate { it.name to it.sha256 }
    assertTrue(
      origH.any { (k, v) -> iter2H[k] != v },
      "Iter 2 output weights must differ from compiled initial weights (training ran across both iterations)",
    )
  }

  @Test
  @Timeout(value = 3, unit = TimeUnit.MINUTES)
  fun `has_context=true without preprocess method fails loudly`() = runTest {
    val planPy = tmpDir.resolve("plan_sup.py")
    Files.writeString(planPy, SUPERVISED_PLAN_PY)

    val fixtureDir = tmpDir.resolve("fixtures_sup_no_preprocess")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir, exportWeights = true, extractConfig = true)
    val config = requireNotNull(compileResult.federateConfig)
    assertFalse(config.hasContext, "Supervised plan must compile with has_context=false")

    // Spoof has_context=true so C++ tries to call preprocess() and fails fast.
    val spoofedConfig = config.copy(
      hasContext = true,
      preprocessParams = listOf("Train"),
    )
    val ptplanPath = tmpDir.resolve("plan_sup_spoofed.ptplan")
    PytorchAgentPlanBundle(fixtureDir.resolve("model.pt"), spoofedConfig).save(ptplanPath)

    val records = (0 until 8).map { i ->
      DatasetRecord(mapOf("x" to i.toFloat(), "y" to i.toFloat()))
    }
    val storage = RLListDatasetStorageView(mapOf("Train:v1" to records))

    val inputWeightsFile = fixtureDir.resolve("input_weights.safetensors")
    val inputStatePath = tmpDir.resolve("input_sup_spoofed.state")
    StateArchiveTestUtil.buildAgentStateArchive(venvDir, inputWeightsFile, inputStatePath, tmpDir)
    val inputState = inputStatePath.toString()

    val outputState = tmpDir.resolve("output_sup_spoofed.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState,
      output = outputState,
      datasets = mapOf("Train" to listOf("v1")),
    )

    val ex = assertThrows<RuntimeException> {
      PytorchAgentEngine(storage, bridge).federate(ctx)
    }
    assertTrue(
      ex.message?.contains("preprocess", ignoreCase = true) == true,
      "Error message should mention 'preprocess'; got: ${ex.message}",
    )
  }

  @Test
  @Timeout(value = 3, unit = TimeUnit.MINUTES)
  fun `preprocess context size limit aborts when exceeded`() = runTest {
    val planPy = tmpDir.resolve("plan_ctxlimit.py")
    Files.writeString(planPy, PPO_PLAN_PY)

    val fixtureDir = tmpDir.resolve("fixtures_ctxlimit")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir, exportWeights = true, extractConfig = true)
    val rawConfig = requireNotNull(compileResult.federateConfig)
    assertTrue(rawConfig.hasContext, "PPO plan must compile with has_context=true")

    // 4-byte limit blows on the very first chunk (single float32 record).
    val tinyLimitConfig = rawConfig.copy(preprocessContextSizeLimitBytes = 4L)

    val ptplanPath = tmpDir.resolve("plan_ctxlimit.ptplan")
    PytorchAgentPlanBundle(fixtureDir.resolve("model.pt"), tinyLimitConfig).save(ptplanPath)

    val records = (0 until 32).map { i ->
      DatasetRecord(mapOf("x" to (i + 1).toFloat() * 0.1f, "r" to (i + 1).toFloat() * 0.05f))
    }
    val storage = RLListDatasetStorageView(mapOf("Experience:v1" to records))

    val inputWeightsFile = fixtureDir.resolve("input_weights.safetensors")
    val inputStatePath = tmpDir.resolve("input_ctxlimit.state")
    StateArchiveTestUtil.buildAgentStateArchive(venvDir, inputWeightsFile, inputStatePath, tmpDir)
    val inputState = inputStatePath.toString()

    val outputState = tmpDir.resolve("output_ctxlimit.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState,
      output = outputState,
      datasets = mapOf("Experience" to listOf("v1")),
    )

    val ex = assertThrows<RuntimeException> {
      PytorchAgentEngine(storage, bridge).federate(ctx)
    }
    assertTrue(
      ex.message?.contains("preprocess context size exceeded limit", ignoreCase = true) == true,
      "Error message should mention 'preprocess context size exceeded limit'; got: ${ex.message}",
    )
  }

  private data class PpoSetup(
    val outputState: String,
    val inputWeightsFile: Path,
    val inputStatePath: Path,
    val fixtureDir: Path,
    val config: org.jetbrains.ifed.engine.pytorch.common.FederateConfigJson,
  )

  private fun prepareFixtureDir(reuseFixture: Path?, suffix: String, planSource: String): Path {
    if (reuseFixture != null) return reuseFixture
    val dir = tmpDir.resolve("fixtures_$suffix")
    val planPy = tmpDir.resolve("plan_$suffix.py")
    Files.writeString(planPy, planSource)
    PytorchCompiler.compile(venvDir, planPy, dir, exportWeights = true, extractConfig = true)
    return dir
  }

  private suspend fun runPpoPipeline(
    suffix: String,
    numRecords: Int,
    planSource: String,
    cacheDir: Path?,
    preprocessCacheOverride: Boolean? = null,
    reuseFixture: Path? = null,
    outputSuffix: String = "",
  ): PpoSetup {
    val fixtureDir = prepareFixtureDir(reuseFixture, suffix, planSource)
    val rawConfig = org.jetbrains.ifed.engine.pytorch.common.FederateConfigJson.parse(
      fixtureDir.resolve("federate_config.json")
    )
    val config = if (preprocessCacheOverride != null) {
      rawConfig.copy(preprocessCache = preprocessCacheOverride)
    } else {
      rawConfig
    }

    val outputTag = if (outputSuffix.isEmpty()) suffix else "${suffix}_$outputSuffix"
    val ptplanPath = tmpDir.resolve("plan_$outputTag.ptplan")
    PytorchAgentPlanBundle(fixtureDir.resolve("model.pt"), config).save(ptplanPath)

    val records = (0 until numRecords).map { i ->
      DatasetRecord(
        mapOf(
          "x" to (i + 1).toFloat() * 0.1f,
          "r" to (i + 1).toFloat() * 0.05f,
        )
      )
    }
    val storage = RLListDatasetStorageView(mapOf("Experience:v1" to records))

    val inputWeightsFile = fixtureDir.resolve("input_weights.safetensors")
    val inputState = tmpDir.resolve("input_$outputTag.state")
    StateArchiveTestUtil.buildAgentStateArchive(venvDir, inputWeightsFile, inputState, tmpDir)

    val outputState = tmpDir.resolve("output_$outputTag.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState.toString(),
      output = outputState,
      datasets = mapOf("Experience" to listOf("v1")),
    )

    PytorchAgentEngine(storage, bridge, cacheDir = cacheDir).federate(ctx)

    return PpoSetup(
      outputState = outputState,
      inputWeightsFile = inputWeightsFile,
      inputStatePath = inputState,
      fixtureDir = fixtureDir,
      config = config,
    )
  }

  // Extracts the first float32 of a named tensor; the wire format isn't a flat
  // safetensors file so we read it through Python.
  private fun readSingleWeightFromArchive(statePath: Path, name: String): Float {
    val script = """
import sys
import torch

state_path = sys.argv[1]
target = sys.argv[2]


def _load(path):
    with open(path, "rb") as f:
        magic = f.read(4)
    if magic == b"PK\x03\x04":
        m = torch.jit.load(path)
        return m.get_state()
    elif magic == b"IFED":
        with open(path, "rb") as f:
            buf = f.read()
        return torch._C._pickle_load_obj(buf[8:])
    raise RuntimeError("unrecognized state file format: " + repr(magic))


loaded = _load(state_path)
for field in loaded:
    if isinstance(field, dict) and field and isinstance(next(iter(field.values())), torch.Tensor):
        if target in field:
            t = field[target].detach().cpu().contiguous().float()
            print(float(t.flatten()[0].item()))
            sys.exit(0)
print("missing", file=sys.stderr)
sys.exit(1)
"""
    val scriptFile = tmpDir.resolve("read_single_weight_${System.nanoTime()}.py").toFile()
    scriptFile.parentFile.mkdirs()
    scriptFile.writeText(script)
    val python = venvDir.resolve("bin/python").toString()
    val proc = ProcessBuilder(python, scriptFile.absolutePath, statePath.toString(), name)
      .redirectErrorStream(true)
      .start()
    val output = proc.inputStream.bufferedReader().readText().trim()
    val exit = proc.waitFor()
    check(exit == 0) { "readSingleWeightFromArchive failed (exit $exit): $output" }
    scriptFile.delete()
    return output.lines().last().toFloat()
  }
}

private class RLListDatasetStorageView(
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
