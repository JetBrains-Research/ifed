package org.jetbrains.ifed.tool

import kotlinx.cli.ExperimentalCli
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue


/** Integration tests for the eager federate() path. */
@OptIn(ExperimentalCli::class)
@Timeout(value = 5, unit = TimeUnit.MINUTES)
class EagerFederateIntegrationTest {

    @TempDir
    lateinit var tmpDir: Path

    private fun runPython(
        python: Path,
        scriptContent: String,
        workDir: Path = tmpDir,
        extraFiles: Map<String, String> = emptyMap(),
    ): Pair<Int, String> =
        org.jetbrains.ifed.tool.runPython(python, scriptContent, workDir, extraFiles)

    private fun runPythonWithCompilePlan(
        python: Path,
        scriptContent: String,
        workDir: Path = tmpDir,
    ): Pair<Int, String> =
        org.jetbrains.ifed.tool.runPythonWithCompilePlan(python, scriptContent, workDir, this)

    @Test
    fun `IT-1 iris example runs end-to-end via python plan_py`() {
        val taskDir = tmpDir.resolve("it1-iris")
        val python = scaffoldAndGetPython(taskDir)

        val planFile = taskDir.resolve("plan.py").toFile()
        planFile.writeText(IRIS_PLAN_PY)

        val process = ProcessBuilder(python.toString(), planFile.absolutePath)
            .redirectErrorStream(true)
            .directory(taskDir.toFile())
            .start()
        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()

        assertEquals(0, exitCode, "iris plan.py failed:\n$output")

        assertTrue(output.contains("init()"), "init() print missing from output:\n$output")
        assertTrue(output.contains("agent 1"), "agent 1 print missing from output:\n$output")
        assertTrue(output.contains("agent 2"), "agent 2 print missing from output:\n$output")
        assertTrue(output.contains("finalize()"), "finalize() print missing from output:\n$output")
        assertTrue(output.contains("round=1"), "Expected round=1 in finalize output:\n$output")

        val expectedKeys = listOf("fc1.weight", "fc1.bias", "fc2.weight", "fc2.bias")
        for (key in expectedKeys) {
            assertTrue(
                output.contains(key),
                "Expected param key '$key' in iris output:\n$output"
            )
        }
    }

    @Test
    fun `IT-2 FedSGD path returns gradients not weights`() {
        val taskDir = tmpDir.resolve("it2-fedsgd")
        val python = scaffoldAndGetPython(taskDir)

        val (exitCode, output) = runPython(
            python,
            """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, federate, load_params, dump_params

# Minimal 2x2 linear model with a single dataset
class SimpleState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Xs(Dataset):
    x = field(float)
    y = field(int)

class TinyModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(2, 2, bias=False)

    def forward(self, data: Xs) -> torch.Tensor:
        return self.fc(torch.stack([data.x, data.x], dim=1))

    def loss(self, output: torch.Tensor, data: Xs) -> torch.Tensor:
        return torch.nn.functional.cross_entropy(output, data.y.long())

    def load(self, state: SimpleState) -> None:
        load_params(self, state.params)

    def dump(self) -> SimpleState:
        return SimpleState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            flow=Flow.Train(optimizer=None),  # FedSGD — no optimizer step
            batch_size=4,
        )

torch.manual_seed(7)
model_init = TinyModel()
initial_weight = model_init.fc.weight.detach().clone()

# Create a minimal 4-row dataset
dataset = [
    Xs.Record(
        x=torch.randn(1).squeeze(),
        y=torch.randint(0, 2, (1,)).squeeze(),
    )
    for _ in range(4)
]

agent_state = SimpleState(
    params={n: p.detach().clone() for n, p in model_init.named_parameters()},
    metrics={},
)

result = federate(TinyModel, agent_state, Xs=dataset)

# FedSGD: dump() must return gradients (different from the original weights)
assert set(result.params.keys()) == {"fc.weight"}, \
    f"Unexpected keys in FedSGD result: {result.params.keys()}"

# The returned values should be gradients, not weights.
# Gradients from a non-trivial loss will be non-zero and different from the weights.
grad_norm = result.params["fc.weight"].norm().item()
weight_norm = initial_weight.norm().item()

# A non-degenerate gradient should be non-zero
assert grad_norm > 0, f"Expected non-zero gradient, got norm={grad_norm}"

# Gradients and weights should be numerically distinct (with overwhelming probability)
are_equal = torch.allclose(result.params["fc.weight"], initial_weight, atol=1e-6)
assert not are_equal, \
    "FedSGD result should be gradients (different from initial weights), but they match"

print(f"PASS: FedSGD gradient norm={grad_norm:.4f}, initial weight norm={weight_norm:.4f}")
            """.trimIndent(),
        )

        assertEquals(0, exitCode, "FedSGD test script failed:\n$output")
        assertTrue(output.contains("PASS"), "Expected PASS in FedSGD output:\n$output")
    }

    @Test
    fun `IT-3 Flow Evaluate does not modify params`() {
        val taskDir = tmpDir.resolve("it3-evaluate")
        val python = scaffoldAndGetPython(taskDir)

        val (exitCode, output) = runPython(
            python,
            """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, federate, load_params, dump_params

class EvalState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class Xs(Dataset):
    x = field(float)
    y = field(int)

class EvalModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(2, 2, bias=False)

    def forward(self, data: Xs) -> torch.Tensor:
        return self.fc(torch.stack([data.x, data.x], dim=1))

    def loss(self, output: torch.Tensor, data: Xs) -> torch.Tensor:
        # loss() is required by ifed.federate() validation, but Flow.Evaluate
        # never calls it — we still define it to satisfy the contract.
        return torch.nn.functional.cross_entropy(output, data.y.long())

    def load(self, state: EvalState) -> None:
        load_params(self, state.params)

    def dump(self) -> EvalState:
        return EvalState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            flow=Flow.Evaluate(),
            batch_size=4,
        )

torch.manual_seed(99)
model_init = EvalModel()
# Capture the initial weights before federate()
initial_params = {n: p.detach().clone() for n, p in model_init.named_parameters()}

dataset = [
    Xs.Record(
        x=torch.randn(1).squeeze(),
        y=torch.randint(0, 2, (1,)).squeeze(),
    )
    for _ in range(4)
]

agent_state = EvalState(
    params=initial_params,
    metrics={},
)

result = federate(EvalModel, agent_state, Xs=dataset)

# Flow.Evaluate: params must be identical to the input params
assert set(result.params.keys()) == set(initial_params.keys()), \
    f"Key mismatch: {result.params.keys()} != {initial_params.keys()}"

for key in initial_params:
    before = initial_params[key]
    after = result.params[key]
    assert torch.allclose(before, after, atol=1e-7), \
        f"Param '{key}' was modified by Flow.Evaluate:\\n  before={before}\\n  after={after}"

print("PASS: Flow.Evaluate leaves params unchanged")
            """.trimIndent(),
        )

        assertEquals(0, exitCode, "Flow.Evaluate test script failed:\n$output")
        assertTrue(output.contains("PASS"), "Expected PASS in Evaluate output:\n$output")
    }

    @Test
    fun `IT-4 compile_plan produces new flow JSON shape for iris plan`() {
        // Direct compile_plan.py invocation; the Kotlin re-serializer drops `flow`.
        val taskDir = tmpDir.resolve("it4-compile-flow")
        val python = scaffoldAndGetPython(taskDir)

        taskDir.resolve("plan.py").toFile().writeText(IRIS_PLAN_PY)

        val (exitCode, output) = runPythonWithCompilePlan(python, """
import os, json, sys, importlib.util

spec = importlib.util.spec_from_file_location("compile_plan", "compile_plan.py")
compile_plan_mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(compile_plan_mod)

plan_path = "${pyEscape(taskDir.resolve("plan.py").toAbsolutePath())}"
model_pt = "model.pt"
model_class_txt = "model_class.txt"
config_json_path = "federate_config.json"

sys.argv = ["compile_plan.py", plan_path, model_pt, model_class_txt,
            "--extract-config", config_json_path]
compile_plan_mod.compile_plan(plan_path, model_pt, model_class_txt)

with open(config_json_path) as f:
    cfg = json.load(f)

assert "flow" in cfg, f"Top-level config must contain 'flow'; got keys: {list(cfg.keys())}"
assert "optimizer" not in cfg, f"Top-level 'optimizer' must be absent; got keys: {list(cfg.keys())}"
assert "local_epochs" not in cfg, f"Top-level 'local_epochs' must be absent (moved into flow); got keys: {list(cfg.keys())}"

flow = cfg["flow"]
assert flow.get("kind") == "train", f"flow.kind must be 'train'; got {flow.get('kind')}"
assert "optimizer" in flow, f"flow must contain 'optimizer'; got keys: {list(flow.keys())}"
assert flow["optimizer"] is not None, "flow.optimizer must be non-null for Sgd"
assert "local_epochs" in flow, f"flow must contain 'local_epochs' (moved from top level); got keys: {list(flow.keys())}"

print("PASS")
        """.trimIndent())

        assertEquals(0, exitCode, "compile_plan invocation failed:\n$output")
        assertTrue(output.contains("PASS"), "Expected PASS in IT-4 output:\n$output")
    }

    @Test
    fun `IT-4b compile_plan produces kind=evaluate for Flow Evaluate plan`() {
        val taskDir = tmpDir.resolve("it4b-compile-evaluate")
        val python = scaffoldAndGetPython(taskDir)

        taskDir.resolve("plan.py").toFile().writeText(
            """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class AggrState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class ServerState(NamedTuple):
    model_params: Dict[str, torch.Tensor]
    round: int

class InterState(NamedTuple):
    round: int

class Xs(Dataset):
    x = field(float)
    y = field(int)

class EvalOnlyModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(1, 2)

    def forward(self, data: Xs) -> torch.Tensor:
        return self.fc(data.x.unsqueeze(-1))

    def loss(self, output: torch.Tensor, data: Xs) -> torch.Tensor:
        return torch.nn.functional.cross_entropy(output, data.y.long())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            flow=Flow.Evaluate(),
        )

def init() -> ServerState:
    return ServerState(model_params=EvalOnlyModel().state_dict(), round=0)

def prepare(server_state: ServerState):
    return AgentState(params=server_state.model_params, metrics={}), InterState(round=server_state.round)

def aggregate(agent_states):
    return AggrState(
        params={k: torch.stack([s.params[k] for s in agent_states]).mean(0) for k in agent_states[0].params},
        metrics={},
    )

def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
    return ServerState(model_params=aggr_state.params, round=inter_state.round + 1)

def test(): pass
            """.trimIndent()
        )

        val (exitCode, output) = runPythonWithCompilePlan(python, """
import os, json, sys, importlib.util

spec = importlib.util.spec_from_file_location("compile_plan", "compile_plan.py")
compile_plan_mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(compile_plan_mod)

plan_path = "${pyEscape(taskDir.resolve("plan.py").toAbsolutePath())}"
model_pt = "model.pt"
model_class_txt = "model_class.txt"
config_json_path = "federate_config.json"

sys.argv = ["compile_plan.py", plan_path, model_pt, model_class_txt,
            "--extract-config", config_json_path]
compile_plan_mod.compile_plan(plan_path, model_pt, model_class_txt)

with open(config_json_path) as f:
    cfg = json.load(f)

assert "flow" in cfg, f"Top-level config must contain 'flow'; got keys: {list(cfg.keys())}"

flow = cfg["flow"]
assert flow.get("kind") == "evaluate", f"flow.kind must be 'evaluate'; got {flow.get('kind')}"
# Flow.Evaluate is just {"kind": "evaluate"} — no optimizer/local_epochs sub-block.
assert "optimizer" not in flow, f"Flow.Evaluate must not carry 'optimizer'; got keys: {list(flow.keys())}"
assert "local_epochs" not in flow, f"Flow.Evaluate must not carry 'local_epochs'; got keys: {list(flow.keys())}"

print("PASS")
        """.trimIndent())

        assertEquals(0, exitCode, "compile_plan invocation failed:\n$output")
        assertTrue(output.contains("PASS"), "Expected PASS in IT-4b output:\n$output")
    }

    @Test
    fun `IT-5 aggregate produces parameter-wise mean of two agents`() {
        val taskDir = tmpDir.resolve("it5-aggregate")
        val python = scaffoldAndGetPython(taskDir)

        val (exitCode, output) = runPython(
            python,
            """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, federate, load_params, dump_params


# ---- State types -----------------------------------------------------------

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class AggrState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]


# ---- Dataset ---------------------------------------------------------------

class Xs(Dataset):
    x = field(float)
    y = field(int)


# ---- Model -----------------------------------------------------------------

class TinyNet(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(2, 2, bias=False)

    def forward(self, data: Xs) -> torch.Tensor:
        return self.fc(torch.stack([data.x, data.x], dim=1))

    def loss(self, output: torch.Tensor, data: Xs) -> torch.Tensor:
        return torch.nn.functional.cross_entropy(output, data.y.long())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.1)),
            batch_size=4,
        )


# ---- aggregate() mirrors iris plan -----------------------------------------

def aggregate(agent_states):
    return AggrState(
        params={
            k: torch.stack([s.params[k] for s in agent_states]).mean(dim=0)
            for k in agent_states[0].params
        },
        metrics={},
    )


# ---- Run simulation --------------------------------------------------------

torch.manual_seed(42)
model_init = TinyNet()
shared_params = {n: p.detach().clone() for n, p in model_init.named_parameters()}

def make_dataset(seed):
    torch.manual_seed(seed)
    return [
        Xs.Record(
            x=torch.randn(1).squeeze(),
            y=torch.randint(0, 2, (1,)).squeeze(),
        )
        for _ in range(8)
    ]

agent_state = AgentState(params=shared_params, metrics={})

# Agent 1
result1 = federate(TinyNet, agent_state, Xs=make_dataset(1))
# Agent 2
result2 = federate(TinyNet, agent_state, Xs=make_dataset(2))

# Aggregate
aggr = aggregate([result1, result2])

# --- Assertions ---

# Keys must match
assert set(aggr.params.keys()) == set(agent_state.params.keys()), \
    f"AggrState key mismatch: {aggr.params.keys()} != {agent_state.params.keys()}"

# Values must equal the element-wise mean
for key in agent_state.params:
    expected = (result1.params[key] + result2.params[key]) / 2.0
    actual = aggr.params[key]
    assert torch.allclose(actual, expected, atol=1e-6), \
        f"Aggregated param '{key}' mismatch:\\n  expected (mean)={expected}\\n  got={actual}"

print(f"PASS: aggregate() over 2 agents produces parameter-wise mean")
print(f"  keys: {list(aggr.params.keys())}")
            """.trimIndent(),
        )

        assertEquals(0, exitCode, "IT-5 aggregate test failed:\n$output")
        assertTrue(output.contains("PASS"), "Expected PASS in IT-5 output:\n$output")
    }

    @Test
    fun `IT-5b aggregate mean is numerically correct for 3 agents with known values`() {
        val taskDir = tmpDir.resolve("it5b-aggregate-known")
        val python = scaffoldAndGetPython(taskDir)

        val (exitCode, output) = runPython(
            python,
            """
import torch
from typing import Dict, NamedTuple

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class AggrState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

def aggregate(agent_states):
    return AggrState(
        params={
            k: torch.stack([s.params[k] for s in agent_states]).mean(dim=0)
            for k in agent_states[0].params
        },
        metrics={},
    )

# Construct 3 agents with deterministic params
w1 = torch.tensor([[1.0, 2.0], [3.0, 4.0]])
w2 = torch.tensor([[5.0, 6.0], [7.0, 8.0]])
w3 = torch.tensor([[9.0, 0.0], [1.0, 2.0]])

b1 = torch.tensor([0.1, 0.2])
b2 = torch.tensor([0.3, 0.4])
b3 = torch.tensor([0.5, 0.6])

s1 = AgentState(params={"weight": w1, "bias": b1}, metrics={})
s2 = AgentState(params={"weight": w2, "bias": b2}, metrics={})
s3 = AgentState(params={"weight": w3, "bias": b3}, metrics={})

aggr = aggregate([s1, s2, s3])

# Expected values (exact arithmetic mean)
expected_weight = (w1 + w2 + w3) / 3.0
expected_bias   = (b1 + b2 + b3) / 3.0

assert set(aggr.params.keys()) == {"weight", "bias"}, \
    f"Unexpected keys: {aggr.params.keys()}"

assert torch.allclose(aggr.params["weight"], expected_weight, atol=1e-6), \
    f"weight mean wrong:\\n  expected={expected_weight}\\n  got={aggr.params['weight']}"

assert torch.allclose(aggr.params["bias"], expected_bias, atol=1e-6), \
    f"bias mean wrong:\\n  expected={expected_bias}\\n  got={aggr.params['bias']}"

print("PASS: 3-agent mean aggregation is numerically correct")
            """.trimIndent(),
        )

        assertEquals(0, exitCode, "IT-5b aggregate test failed:\n$output")
        assertTrue(output.contains("PASS"), "Expected PASS in IT-5b output:\n$output")
    }

    @Test
    fun `IT-6 full prepare federate aggregate finalize round-trip with NamedTuple states`() {
        val taskDir = tmpDir.resolve("it6-roundtrip")
        val python = scaffoldAndGetPython(taskDir)

        val (exitCode, output) = runPython(
            python,
            """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, federate, load_params, dump_params


class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class AggrState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class ServerState(NamedTuple):
    model_params: Dict[str, torch.Tensor]
    round: int

class InterState(NamedTuple):
    round: int

class Xs(Dataset):
    x = field(float)
    y = field(int)

class Net(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc1 = nn.Linear(2, 4)
        self.fc2 = nn.Linear(4, 2)

    def forward(self, data: Xs) -> torch.Tensor:
        x = torch.stack([data.x, data.x], dim=1)
        return self.fc2(torch.relu(self.fc1(x)))

    def loss(self, output: torch.Tensor, data: Xs) -> torch.Tensor:
        return torch.nn.functional.cross_entropy(output, data.y.long())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)),
            batch_size=4,
        )

def init() -> ServerState:
    model = Net()
    return ServerState(model_params=model.state_dict(), round=0)

def prepare(server_state: ServerState):
    return (
        AgentState(params=server_state.model_params, metrics={}),
        InterState(round=server_state.round),
    )

def aggregate(agent_states):
    return AggrState(
        params={k: torch.stack([s.params[k] for s in agent_states]).mean(0)
                for k in agent_states[0].params},
        metrics={},
    )

def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
    return ServerState(
        model_params=aggr_state.params,
        round=inter_state.round + 1,
    )

# ---- Execute one round ------------------------------------------------------

torch.manual_seed(0)
server_state = init()

assert server_state.round == 0, f"Expected round=0, got {server_state.round}"
expected_keys = {"fc1.weight", "fc1.bias", "fc2.weight", "fc2.bias"}
assert set(server_state.model_params.keys()) == expected_keys, \
    f"init() keys: {server_state.model_params.keys()}"

agent_state, inter_state = prepare(server_state)

assert isinstance(agent_state, AgentState), f"prepare() agent_state type: {type(agent_state)}"
assert isinstance(inter_state, InterState), f"prepare() inter_state type: {type(inter_state)}"
assert set(agent_state.params.keys()) == expected_keys, \
    f"prepare() agent_state keys: {agent_state.params.keys()}"

def make_data(seed):
    torch.manual_seed(seed)
    return [Xs.Record(x=torch.randn(1).squeeze(), y=torch.randint(0,2,(1,)).squeeze())
            for _ in range(8)]

result1 = federate(Net, agent_state, Xs=make_data(10))
result2 = federate(Net, agent_state, Xs=make_data(20))

assert isinstance(result1, AgentState), f"federate() result type: {type(result1)}"
assert set(result1.params.keys()) == expected_keys, f"federate() keys: {result1.params.keys()}"

aggr_state = aggregate([result1, result2])

assert isinstance(aggr_state, AggrState), f"aggregate() result type: {type(aggr_state)}"
assert set(aggr_state.params.keys()) == expected_keys, \
    f"aggregate() keys: {aggr_state.params.keys()}"

# Verify mean: each param in aggr_state equals (result1.params + result2.params) / 2
for k in expected_keys:
    expected_mean = (result1.params[k] + result2.params[k]) / 2.0
    assert torch.allclose(aggr_state.params[k], expected_mean, atol=1e-6), \
        f"aggregate() mean wrong for '{k}'"

new_server_state = finalize(aggr_state, inter_state)

assert isinstance(new_server_state, ServerState), \
    f"finalize() result type: {type(new_server_state)}"
assert new_server_state.round == 1, f"Expected round=1, got {new_server_state.round}"
assert set(new_server_state.model_params.keys()) == expected_keys, \
    f"finalize() keys: {new_server_state.model_params.keys()}"

print("PASS: full round-trip prepare->federate->aggregate->finalize with NamedTuple states")
            """.trimIndent(),
        )

        assertEquals(0, exitCode, "IT-6 round-trip test failed:\n$output")
        assertTrue(output.contains("PASS"), "Expected PASS in IT-6 output:\n$output")
    }

    // ---------------------------------------------------------------------------
    // Inline iris plan (fallback for IT-1 when classpath resource not available)
    // ---------------------------------------------------------------------------

    companion object {
        /**
         * Inline copy of the migrated iris plan. Used when the examples/ directory
         * is not on the classpath (e.g. isolated CI environments).
         *
         * Matches examples/pytorch-iris-classification/plan.py exactly except that
         * the dataset is synthetic random data (no CSV dependency).
         */
        private val IRIS_PLAN_PY = """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params


class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]


class AggrState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]


class ServerState(NamedTuple):
    model_params: Dict[str, torch.Tensor]
    round: int


class InterState(NamedTuple):
    round: int


class Iris(Dataset):
    sepal_length = field(float)
    sepal_width = field(float)
    petal_length = field(float)
    petal_width = field(float)
    species = field(int)


class IrisClassifier(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc1 = nn.Linear(4, 16)
        self.fc2 = nn.Linear(16, 3)

    def forward(self, data: Iris) -> torch.Tensor:
        x = torch.cat([
            data.sepal_length.unsqueeze(1),
            data.sepal_width.unsqueeze(1),
            data.petal_length.unsqueeze(1),
            data.petal_width.unsqueeze(1),
        ], dim=1)
        x = torch.relu(self.fc1(x))
        return self.fc2(x)

    def loss(self, output: torch.Tensor, data: Iris) -> torch.Tensor:
        return torch.nn.functional.cross_entropy(output, data.species.long())

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

    @staticmethod
    def federate() -> FederateConfig:
        return FederateConfig(
            flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01, momentum=0.9)),
            batch_size=32,
        )


def init() -> ServerState:
    model = IrisClassifier()
    return ServerState(model_params=model.state_dict(), round=0)


def prepare(server_state: ServerState):
    return (
        AgentState(params=server_state.model_params, metrics={}),
        InterState(round=server_state.round),
    )


def aggregate(agent_states):
    return AggrState(
        params={
            key: torch.stack([s.params[key] for s in agent_states]).mean(dim=0)
            for key in agent_states[0].params
        },
        metrics={},
    )


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
    return ServerState(
        model_params=aggr_state.params,
        round=inter_state.round + 1,
    )


def test():
    from ifed import federate

    server_state = init()
    print(f"init() => round={server_state.round}, params={list(server_state.model_params.keys())}")

    agent_state, inter_state = prepare(server_state)

    def run_agent(name: str) -> AgentState:
        dataset = [
            Iris.Record(
                sepal_length=torch.randn(1).squeeze(),
                sepal_width=torch.randn(1).squeeze(),
                petal_length=torch.randn(1).squeeze(),
                petal_width=torch.randn(1).squeeze(),
                species=torch.randint(0, 3, (1,)).squeeze(),
            )
            for _ in range(10)
        ]
        result = federate(IrisClassifier, agent_state, Iris=dataset)
        print(f"{name}: federate() => params={list(result.params.keys())}")
        return result

    agent_state1 = run_agent("agent 1")
    agent_state2 = run_agent("agent 2")

    aggr_state = aggregate([agent_state1, agent_state2])
    final_state = finalize(aggr_state, inter_state)
    print(f"finalize() => round={final_state.round}")


if __name__ == "__main__":
    test()
        """.trimIndent()
    }
}
