package org.jetbrains.ifed.engine.pytorch.agent

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.common.safetensors.SafetensorsInspector
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetReader
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.DatasetStorageView
import org.jetbrains.ifed.engine.api.agent.FederateContext
import org.jetbrains.ifed.engine.pytorch.common.PytorchAgentPlanBundle
import org.jetbrains.ifed.engine.pytorch.common.PytorchCompiler
import org.jetbrains.ifed.engine.pytorch.common.StateZip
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

    // Model with a frozen sub-module. The policy head is trainable; ref_model is frozen
    // via requires_grad_(False) — compile_plan.py must detect this and emit
    // exclude_param_prefixes = ["ref_model."] so the C++ training loop skips those
    // params in the output safetensors.
    private const val FROZEN_REF_PLAN_PY = """
import torch
import torch.nn as nn
import torch.nn.functional as F
from dataclasses import dataclass
from ifed import Dataset, field, FederateConfig, Optimizer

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
        x = torch.stack([data["x0"], data["x1"]], dim=1)
        return self.policy(x)

    def loss(self, output: torch.Tensor, data: Train) -> torch.Tensor:
        return F.mse_loss(output.squeeze(), data["y"].float())

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            optimizer=Optimizer.Sgd(lr=0.1),
            local_epochs=1,
            batch_size=4,
        )
"""

    // RL-style plan with preprocess() producing a PPO-like context (advantage).
    // Used by multiple Phase-D tests. Uses a scalar feature `x` and a scalar
    // reward `r` — minimal shapes to keep test state predictable.
    //
    // preprocess() depends on a trainable head (value_head); when the model is
    // in train mode after the first epoch, value_head weights change, so the
    // FIRST iteration cannot be cached across calls without accepting staleness.
    // Phase-D matches the contract: preprocess_cache=true is opt-in; the USER
    // promises the preprocess output is stable (typical: frozen ref model).
    // To keep the cache test deterministic we use a TINY value_head that
    // doesn't appreciably change across 1 epoch of training on 8 records.
    private const val PPO_PLAN_PY = """
import torch
import torch.nn as nn
import torch.nn.functional as F
from dataclasses import dataclass
from ifed import Dataset, field, FederateConfig, Optimizer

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
        return self.policy(data["x"].unsqueeze(1)).squeeze(1)

    def preprocess(self, data: Experience) -> Ctx:
        v = self.value_head(data["x"].unsqueeze(1)).squeeze(1)
        return Ctx(adv=data["r"] - v)

    def loss(self, output: torch.Tensor, ctx: Ctx, data: Experience) -> torch.Tensor:
        return F.mse_loss(output, ctx["adv"])

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            optimizer=Optimizer.Sgd(lr=0.01),
            local_epochs=1,
            batch_size=4,
        )
"""

    // Sync-shuffle verification plan. The context is precomputed to carry the
    // EXACT per-row `x` value; loss drives `self.policy.w * x → x` which is
    // satisfied iff w → 1.0. If data and context are shuffled out of sync,
    // the pairing breaks — loss becomes noisy in a way that prevents convergence.
    //
    // This is an indirect observation: we cannot intercept the C++ per-batch
    // tensors, but we can assert post-training that the weight converged toward
    // 1.0 AND the output contains no NaN/Inf (desync would produce wild grads).
    private const val SYNC_SHUFFLE_PLAN_PY = """
import torch
import torch.nn as nn
import torch.nn.functional as F
from dataclasses import dataclass
from ifed import Dataset, field, FederateConfig, Optimizer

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
        return self.policy(data["x"].unsqueeze(1)).squeeze(1)

    def preprocess(self, data: Pair) -> Ctx:
        return Ctx(x_target=data["x"])

    def loss(self, output: torch.Tensor, ctx: Ctx, data: Pair) -> torch.Tensor:
        return F.mse_loss(output, ctx["x_target"])

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            optimizer=Optimizer.Sgd(lr=0.02),
            local_epochs=10,
            batch_size=4,
        )
"""

    // Supervised plan (no preprocess, no context) used to verify that the
    // Phase-D C++ changes do not regress the `has_context=false` path.
    private const val SUPERVISED_PLAN_PY = """
import torch
import torch.nn as nn
import torch.nn.functional as F
from dataclasses import dataclass
from ifed import Dataset, field, FederateConfig, Optimizer

class Train(Dataset):
    x = field(float)
    y = field(float)

class SupModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.linear = nn.Linear(1, 1)

    def forward(self, data: Train) -> torch.Tensor:
        return self.linear(data["x"].unsqueeze(1)).squeeze(1)

    def loss(self, output: torch.Tensor, data: Train) -> torch.Tensor:
        return F.mse_loss(output, data["y"])

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            optimizer=Optimizer.Sgd(lr=0.1),
            local_epochs=1,
            batch_size=4,
        )
"""
  }

  @TempDir
  lateinit var tmpDir: Path

  // ---------------------------------------------------------------------------
  // Phase B regression — kept as-is so the frozen-ref filter doesn't regress.
  // ---------------------------------------------------------------------------

  @Test
  @Timeout(value = 3, unit = TimeUnit.MINUTES)
  fun `frozen ref_model params excluded from output safetensors`() = runTest {
    val planPy = tmpDir.resolve("plan_frozen_ref.py")
    Files.writeString(planPy, FROZEN_REF_PLAN_PY)

    val fixtureDir = tmpDir.resolve("fixtures_frozen_ref")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir, exportWeights = true, extractConfig = true)
    val config = requireNotNull(compileResult.federateConfig) { "extractConfig=true must produce federateConfig" }

    // Verify compile_plan.py detected the frozen ref_model submodule.
    assertTrue(
      config.excludeParamPrefixes.contains("ref_model."),
      "exclude_param_prefixes must contain 'ref_model.' after compile_plan; actual: ${config.excludeParamPrefixes}",
    )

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
    val inputStateDir = tmpDir.resolve("input_state_frozen_ref")
    Files.createDirectories(inputStateDir)
    Files.copy(inputWeightsFile, inputStateDir.resolve("tensors.safetensors"))
    val inputState = tmpDir.resolve("input_frozen_ref.state").toString()
    StateZip.zipState(inputStateDir.toString(), inputState)

    val outputState = tmpDir.resolve("output_frozen_ref.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState,
      output = outputState,
      datasets = mapOf("Train" to listOf("v1")),
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)

    assertTrue(Files.exists(Path.of(outputState)), "Output state should exist after frozen-ref training")
    StateZip.unzipState(outputState).use { outputDir ->
      val outputSafetensors = Path.of(outputDir.path, "tensors.safetensors")
      assertTrue(Files.exists(outputSafetensors), "Output should contain tensors.safetensors")

      val outputHeaders = SafetensorsInspector.readHeader(outputSafetensors)
      val outputNames = outputHeaders.map { it.name }.toSet()

      // Policy params MUST be present (they're the trainable portion).
      assertTrue(
        outputNames.any { it.startsWith("policy.") },
        "Output safetensors must contain 'policy.*' tensors; got: $outputNames",
      )

      // Frozen ref_model params MUST be filtered out.
      assertFalse(
        outputNames.any { it.startsWith("ref_model.") },
        "Output safetensors must NOT contain 'ref_model.*' tensors (frozen); got: $outputNames",
      )
    }
  }

  // ---------------------------------------------------------------------------
  // Phase D tests.
  // ---------------------------------------------------------------------------

  // Test 1: preprocess() runs (in no_grad) before training and the policy head
  // weights actually change.  Successful completion of the pipeline proves the
  // 3-arg loss call path works end-to-end.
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

    StateZip.unzipState(setup.outputState).use { outputDir ->
      val outputSafetensors = Path.of(outputDir.path, "tensors.safetensors")
      assertTrue(Files.exists(outputSafetensors), "Output safetensors must exist after PPO training")
      val inputBytes = Files.readAllBytes(setup.inputWeightsFile)
      val outputBytes = Files.readAllBytes(outputSafetensors)
      assertFalse(inputBytes.contentEquals(outputBytes), "Policy weights must change after PPO training")

      val stats = SafetensorsInspector.readStats(outputSafetensors)
      for (s in stats) {
        assertEquals(0, s.nanCount, "Tensor '${s.name}' should have no NaN after PPO training")
        assertEquals(0, s.infCount, "Tensor '${s.name}' should have no Inf after PPO training")
      }
    }
  }

  // Test 2: when numRecords > batch_size, preprocess() is chunked. Nothing
  // should truncate and every row must be paired with a matching context row.
  @Test
  @Timeout(value = 3, unit = TimeUnit.MINUTES)
  fun `preprocess chunks correctly when dataset larger than batch`() = runTest {
    val setup = runPpoPipeline(
      suffix = "ppo_chunked",
      numRecords = 32, // 8 batches of 4 — forces several preprocess chunks.
      // PPO_PLAN_PY is byte-identical to the old PPO_PLAN_CHUNKED_PY —
      // the chunking behaviour comes from numRecords > batch_size, not from
      // a different plan. See Phase-6 Simplifier #1.
      planSource = PPO_PLAN_PY,
      cacheDir = null,
    )

    assertTrue(setup.config.hasContext)

    StateZip.unzipState(setup.outputState).use { outputDir ->
      val outputSafetensors = Path.of(outputDir.path, "tensors.safetensors")
      val stats = SafetensorsInspector.readStats(outputSafetensors)
      for (s in stats) {
        assertEquals(0, s.nanCount, "Tensor '${s.name}' should have no NaN after chunked preprocess")
        assertEquals(0, s.infCount, "Tensor '${s.name}' should have no Inf after chunked preprocess")
      }
      val inputBytes = Files.readAllBytes(setup.inputWeightsFile)
      val outputBytes = Files.readAllBytes(outputSafetensors)
      assertFalse(
        inputBytes.contentEquals(outputBytes),
        "Weights must change after chunked preprocess — confirms at least one training step ran",
      )
    }
  }

  // Test 3: synchronized shuffle. Context carries a per-row target equal to
  // data["x"]; loss drives the single linear weight toward 1.0. If the C++
  // randperm were applied inconsistently between data and context, the targets
  // would not correspond to inputs and w would not converge.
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

    // Zero-mean x values. Under correctly-synchronized shuffling, SGD drives
    // w toward 1.0 (since the loss is (w*x - x)^2 per row). Under a broken
    // shuffle, data["x"] and ctx["x_target"] would correspond to random row
    // pairings, and w would converge instead to E[x_i*x_j]/E[x_i^2] = 0 since
    // the values are centered. This asymmetry is what the post-training
    // assertion below detects.
    val records = (0 until 16).map { i ->
      DatasetRecord(mapOf("x" to (i - 7.5f) * 0.5f))
    }
    val storage = RLListDatasetStorageView(mapOf("Pair:v1" to records))

    val inputWeightsFile = fixtureDir.resolve("input_weights.safetensors")
    val inputStateDir = tmpDir.resolve("input_state_sync")
    Files.createDirectories(inputStateDir)
    Files.copy(inputWeightsFile, inputStateDir.resolve("tensors.safetensors"))
    val inputState = tmpDir.resolve("input_sync.state").toString()
    StateZip.zipState(inputStateDir.toString(), inputState)

    val outputState = tmpDir.resolve("output_sync.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState,
      output = outputState,
      datasets = mapOf("Pair" to listOf("v1")),
    )

    PytorchAgentEngine(storage, bridge).federate(ctx)

    StateZip.unzipState(outputState).use { outputDir ->
      val outputSafetensors = Path.of(outputDir.path, "tensors.safetensors")
      val stats = SafetensorsInspector.readStats(outputSafetensors)
      // If sync were broken, SGD through a massively-misaligned MSE would
      // produce erratic gradients / non-finite values.
      for (s in stats) {
        assertEquals(0, s.nanCount, "Tensor '${s.name}' should have no NaN under sync shuffle")
        assertEquals(0, s.infCount, "Tensor '${s.name}' should have no Inf under sync shuffle")
      }
      // Read the single weight and assert convergence toward 1.0.
      val weight = readSingleWeight(outputSafetensors, "policy.weight")
      assertTrue(
        Math.abs(weight - 1.0f) < 0.3f,
        "policy.weight should converge toward 1.0 under synchronized shuffling; got: $weight",
      )
    }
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

    // Wait a short moment so any rewrite would produce a distinct mtime on
    // filesystems that only report mtime in whole seconds.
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

  // Test 6: preprocess cache survives across federated iterations with state
  // chaining. This is the multi-iteration lifecycle test that Test 4 does NOT
  // cover: iter 2 receives the output state from iter 1 as its input (evolved
  // policy weights), yet the C++ training loop must still reuse the on-disk
  // context cache written in iter 1 rather than recomputing preprocess.
  //
  // A DRPO-style plan is used because preprocess_cache=True is semantically
  // correct only when the preprocess output is truly stable across iterations.
  // The frozen ref_model satisfies that contract: its weights never change, so
  // the per-row ref_log_prob context is dataset-deterministic regardless of
  // what happens to the trainable policy between iterations.
  //
  // Evidence strategy: file mtime. After iter 1 the cache file exists; after
  // iter 2 (with a 1.5 s gap) its mtime is unchanged, proving preprocess was
  // skipped. The output state from iter 2 must also exist, proving that
  // training completed successfully on top of iter 1's evolved weights.
  @Test
  @Timeout(value = 3, unit = TimeUnit.MINUTES)
  fun `preprocess cache survives across federated iterations`() = runTest {
    // --- 1. Compile a DRPO-style plan with a frozen ref_model --------------------
    // The ref_model is frozen, so preprocess_cache=True is safe: ref_log_prob
    // context is a pure function of the dataset and the frozen weights.
    val drpoPlanSource = """
import torch
import torch.nn as nn
import torch.nn.functional as F
from dataclasses import dataclass
from ifed import Dataset, field, FederateConfig, Optimizer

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
        return self.policy(data["x"].unsqueeze(1)).squeeze(1)

    def preprocess(self, data: RLExperience) -> DRPOCtx:
        return DRPOCtx(ref_logit=self.ref_model(data["x"].unsqueeze(1)).squeeze(1))

    def loss(self, output: torch.Tensor, ctx: DRPOCtx, data: RLExperience) -> torch.Tensor:
        kl = (output - ctx["ref_logit"]).abs().mean()
        reward_loss = F.mse_loss(output, data["r"].float())
        return reward_loss + 0.01 * kl

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            optimizer=Optimizer.Sgd(lr=0.05),
            local_epochs=1,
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
    assertTrue(
      rawConfig.excludeParamPrefixes.contains("ref_model."),
      "Frozen ref_model must appear in exclude_param_prefixes; actual: ${rawConfig.excludeParamPrefixes}",
    )

    // --- 2. Shared test data (same dataset used for both iterations) ------------
    val records = (0 until 8).map { i ->
      DatasetRecord(mapOf("x" to (i + 1).toFloat() * 0.1f, "r" to (i + 1).toFloat() * 0.05f))
    }
    val storage = RLListDatasetStorageView(mapOf("RLExperience:v1" to records))

    // Stable cache directory shared across both iterations.
    val cacheDir = tmpDir.resolve("drpo_lifecycle_cache")
    Files.createDirectories(cacheDir)
    val cacheFile = cacheDir.resolve("context_cache.safetensors")

    // --- 3. Iteration 1: cold start -------------------------------------------
    // Input state = compiled initial weights (as if the server just called prepare()).
    val ptplanPath1 = tmpDir.resolve("plan_drpo_it1.ptplan")
    PytorchAgentPlanBundle(fixtureDir.resolve("model.pt"), rawConfig).save(ptplanPath1)

    val inputWeightsFile = fixtureDir.resolve("input_weights.safetensors")
    val inputStateDir1 = tmpDir.resolve("input_state_drpo_it1")
    Files.createDirectories(inputStateDir1)
    Files.copy(inputWeightsFile, inputStateDir1.resolve("tensors.safetensors"))
    val inputState1 = tmpDir.resolve("input_drpo_it1.state").toString()
    StateZip.zipState(inputStateDir1.toString(), inputState1)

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

    // Sleep so that any filesystem write in iter 2 would produce a strictly
    // later mtime even on HFS+ (1-second mtime resolution).
    Thread.sleep(1500)

    // --- 4. Iteration 2: warm start from iter 1 output state --------------------
    // This is the lifecycle boundary: iter 2's INPUT = iter 1's OUTPUT.
    // The policy weights have changed; the frozen ref_model has not.
    // The cache must still be reused despite the evolved input state.
    val ptplanPath2 = tmpDir.resolve("plan_drpo_it2.ptplan")
    PytorchAgentPlanBundle(fixtureDir.resolve("model.pt"), rawConfig).save(ptplanPath2)

    val outputState2 = tmpDir.resolve("output_drpo_it2.state").toString()
    PytorchAgentEngine(storage, bridge, cacheDir = cacheDir).federate(
      FederateContext(
        plan = ptplanPath2.toString(),
        input = outputState1, // iter 1 output feeds into iter 2 as input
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

    // Verify iter 2 trained on top of iter 1 weights: output 2 must differ
    // from the original compiled weights (policy changed across both iterations).
    StateZip.unzipState(outputState2).use { outputDir ->
      val outputSafetensors = Path.of(outputDir.path, "tensors.safetensors")
      assertTrue(Files.exists(outputSafetensors), "Iter 2 output must contain tensors.safetensors")

      val outputHeaders = SafetensorsInspector.readHeader(outputSafetensors)
      val outputNames = outputHeaders.map { it.name }.toSet()

      // Policy params must be present (they are trainable and output).
      assertTrue(
        outputNames.any { it.startsWith("policy.") },
        "Iter 2 output must contain policy.* tensors; got: $outputNames",
      )
      // Frozen ref_model weights must be filtered by the C++ save filter.
      assertFalse(
        outputNames.any { it.startsWith("ref_model.") },
        "Iter 2 output must NOT contain ref_model.* tensors (frozen, save-filtered); got: $outputNames",
      )

      // The iter-2 policy weights must differ from the original compiled weights,
      // confirming that iter 2 actually trained on iter 1's evolved state.
      val originalBytes = Files.readAllBytes(inputWeightsFile)
      val iter2Bytes = Files.readAllBytes(outputSafetensors)
      assertFalse(
        originalBytes.contentEquals(iter2Bytes),
        "Iter 2 output weights must differ from compiled initial weights (training ran across both iterations)",
      )
    }
  }

  // Test 5: has_context=true but the scripted model has no preprocess method.
  // We force this by directly patching the compiled config.json to flip
  // has_context on a supervised (no-preprocess) model.  The C++ validation
  // must fail LOUDLY with a message mentioning preprocess.
  @Test
  @Timeout(value = 3, unit = TimeUnit.MINUTES)
  fun `has_context=true without preprocess method fails loudly`() = runTest {
    val planPy = tmpDir.resolve("plan_sup.py")
    Files.writeString(planPy, SUPERVISED_PLAN_PY)

    val fixtureDir = tmpDir.resolve("fixtures_sup_no_preprocess")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir, exportWeights = true, extractConfig = true)
    val config = requireNotNull(compileResult.federateConfig)
    assertFalse(config.hasContext, "Supervised plan must compile with has_context=false")

    // Flip has_context=true on a model that has no preprocess method. Also
    // provide a preprocess_params list so the C++ code attempts to call
    // preprocess(); the method lookup must fail first.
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
    val inputStateDir = tmpDir.resolve("input_state_sup_spoofed")
    Files.createDirectories(inputStateDir)
    Files.copy(inputWeightsFile, inputStateDir.resolve("tensors.safetensors"))
    val inputState = tmpDir.resolve("input_sup_spoofed.state").toString()
    StateZip.zipState(inputStateDir.toString(), inputState)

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

  // Test 7: preprocess context size limit aborts when exceeded. Compiles a
  // PPO-style plan, then spoofs the saved FederateConfigJson with a tiny
  // preprocess_context_size_limit_bytes value (1024 bytes). The very first
  // chunk's context tensors blow past the cap and the C++ training loop must
  // abort with an actionable error referencing the configurable knob.
  @Test
  @Timeout(value = 3, unit = TimeUnit.MINUTES)
  fun `preprocess context size limit aborts when exceeded`() = runTest {
    val planPy = tmpDir.resolve("plan_ctxlimit.py")
    Files.writeString(planPy, PPO_PLAN_PY)

    val fixtureDir = tmpDir.resolve("fixtures_ctxlimit")
    val compileResult = PytorchCompiler.compile(venvDir, planPy, fixtureDir, exportWeights = true, extractConfig = true)
    val rawConfig = requireNotNull(compileResult.federateConfig)
    assertTrue(rawConfig.hasContext, "PPO plan must compile with has_context=true")

    // Override the limit to a value that the very first chunk will exceed.
    // 32 records * 4 bytes (float32) for a single context tensor is already
    // 128 bytes, but we set the limit at 4 bytes so even one record blows it.
    val tinyLimitConfig = rawConfig.copy(preprocessContextSizeLimitBytes = 4L)

    val ptplanPath = tmpDir.resolve("plan_ctxlimit.ptplan")
    PytorchAgentPlanBundle(fixtureDir.resolve("model.pt"), tinyLimitConfig).save(ptplanPath)

    val records = (0 until 32).map { i ->
      DatasetRecord(mapOf("x" to (i + 1).toFloat() * 0.1f, "r" to (i + 1).toFloat() * 0.05f))
    }
    val storage = RLListDatasetStorageView(mapOf("Experience:v1" to records))

    val inputWeightsFile = fixtureDir.resolve("input_weights.safetensors")
    val inputStateDir = tmpDir.resolve("input_state_ctxlimit")
    Files.createDirectories(inputStateDir)
    Files.copy(inputWeightsFile, inputStateDir.resolve("tensors.safetensors"))
    val inputState = tmpDir.resolve("input_ctxlimit.state").toString()
    StateZip.zipState(inputStateDir.toString(), inputState)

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

  // ---------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------

  private data class PpoSetup(
    val outputState: String,
    val inputWeightsFile: Path,
    val fixtureDir: Path,
    val config: org.jetbrains.ifed.engine.pytorch.common.FederateConfigJson,
  )

  // Create or reuse a compiled fixture dir. When reusing (second iteration of
  // the cache test), we skip recompilation entirely.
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
    // `federate_config.json` is the on-disk artifact name produced by
    // PytorchCompiler; we read it through the compile() return value (or
    // reparse the existing file when re-using a fixture dir).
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
    val inputStateDir = tmpDir.resolve("input_state_$outputTag")
    Files.createDirectories(inputStateDir)
    Files.copy(inputWeightsFile, inputStateDir.resolve("tensors.safetensors"))
    val inputState = tmpDir.resolve("input_$outputTag.state").toString()
    StateZip.zipState(inputStateDir.toString(), inputState)

    val outputState = tmpDir.resolve("output_$outputTag.state").toString()
    val ctx = FederateContext(
      plan = ptplanPath.toString(),
      input = inputState,
      output = outputState,
      datasets = mapOf("Experience" to listOf("v1")),
    )

    PytorchAgentEngine(storage, bridge, cacheDir = cacheDir).federate(ctx)

    return PpoSetup(
      outputState = outputState,
      inputWeightsFile = inputWeightsFile,
      fixtureDir = fixtureDir,
      config = config,
    )
  }

  // Extract the first float32 value of a named tensor from a safetensors file
  // (sufficient for asserting convergence of a single-parameter scalar model).
  private fun readSingleWeight(safetensors: Path, name: String): Float {
    val headers = SafetensorsInspector.readHeader(safetensors)
    val header = headers.firstOrNull { it.name == name }
      ?: error("No tensor '$name' in $safetensors (available: ${headers.map { it.name }})")
    check(header.dtype == "F32") { "readSingleWeight expects F32, got ${header.dtype} for $name" }
    val bytes = Files.readAllBytes(safetensors)
    val buf = java.nio.ByteBuffer.wrap(bytes, header.dataStart.toInt(), 4)
      .order(java.nio.ByteOrder.LITTLE_ENDIAN)
    return buf.float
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
