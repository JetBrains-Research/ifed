package org.jetbrains.ifed.engine.pytorch.agent

import java.nio.file.Files
import java.nio.file.Path

/** Test helpers for building/reading the torch-archive state wire format. */
object StateArchiveTestUtil {
  fun buildAgentStateArchive(
    venvDir: Path,
    weightsPath: Path,
    outPath: Path,
    tmpDir: Path,
  ) {
    Files.createDirectories(outPath.parent ?: tmpDir)
    // Synthesize a plan module containing AgentState so ifed._make_wrapper_class
    // — the same code path runner.py exercises in production — drives serialization.
    val planDir = tmpDir.resolve("state_archive_plan_${System.nanoTime()}")
    Files.createDirectories(planDir)
    val planPy = planDir.resolve("plan.py")
    Files.writeString(planPy, """
import torch
from typing import Dict, NamedTuple


class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]
""".trimIndent())

    val script = """
import importlib.util
import sys
import torch
from safetensors.torch import load_file

plan_dir = sys.argv[1]
weights_path = sys.argv[2]
out_path = sys.argv[3]

if plan_dir not in sys.path:
    sys.path.insert(0, plan_dir)
spec = importlib.util.spec_from_file_location("plan", plan_dir + "/plan.py")
plan = importlib.util.module_from_spec(spec)
sys.modules["plan"] = plan
spec.loader.exec_module(plan)

from ifed_server.state import _make_wrapper_class

tensors = load_file(weights_path)
state = plan.AgentState(params=tensors, metrics={"_": 0.0})
wrapper_cls = _make_wrapper_class(plan.AgentState, plan)
scripted = torch.jit.script(wrapper_cls(state))
torch.jit.save(scripted, out_path)
"""
    val scriptFile = tmpDir.resolve("build_state_${System.nanoTime()}.py").toFile()
    scriptFile.parentFile.mkdirs()
    scriptFile.writeText(script)
    val python = venvDir.resolve("bin/python").toString()
    val proc = ProcessBuilder(
      python, scriptFile.absolutePath,
      planDir.toString(), weightsPath.toString(), outPath.toString(),
    )
      .redirectErrorStream(true)
      .start()
    val output = proc.inputStream.bufferedReader().readText()
    val exit = proc.waitFor()
    check(exit == 0) {
      "buildAgentStateArchive failed (exit $exit): $output"
    }
    scriptFile.delete()
    planPy.toFile().delete()
    planDir.toFile().delete()
  }

  data class TensorStat(
    val name: String,
    val nbytes: Long,
    val nanCount: Long,
    val infCount: Long,
    val sha256: String,
  )

  data class Stats(
    val tensorNames: List<String>,
    val tensorStats: List<TensorStat>,
    val metrics: Map<String, Double>,
  )

  /** Reads either wire format (zip-archive or IFED single-blob). */
  fun readStateArchive(venvDir: Path, statePath: Path, tmpDir: Path): Stats {
    val script = """
import sys
import json
import hashlib
import torch

state_path = sys.argv[1]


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

# Identify params (dict-of-Tensor) and metrics (dict-of-scalar) by first value type.
params: dict = {}
metrics: dict = {}
for field in loaded:
    if isinstance(field, dict) and field:
        first_value = next(iter(field.values()))
        if isinstance(first_value, torch.Tensor):
            params = field
        else:
            metrics = field
    elif isinstance(field, dict):
        # Empty dict: assign to whichever slot is still empty.
        if not params:
            params = field
        elif not metrics:
            metrics = field

tensor_names = sorted(params.keys())
tensor_stats = []
for name in tensor_names:
    t = params[name].detach().contiguous().cpu()
    nan_count = int(torch.isnan(t).sum().item()) if t.is_floating_point() else 0
    inf_count = int(torch.isinf(t).sum().item()) if t.is_floating_point() else 0
    h = hashlib.sha256(t.numpy().tobytes()).hexdigest()
    tensor_stats.append({
        "name": name,
        "nbytes": t.numel() * t.element_size(),
        "nan_count": nan_count,
        "inf_count": inf_count,
        "sha256": h,
    })

print(json.dumps({
    "tensor_names": tensor_names,
    "tensor_stats": tensor_stats,
    "metrics": {k: float(v) for k, v in metrics.items()},
}))
"""
    return runStatsScript(venvDir, script, statePath, tmpDir)
  }

  private fun runStatsScript(venvDir: Path, script: String, arg: Path, tmpDir: Path): Stats {
    val scriptFile = tmpDir.resolve("read_state_${System.nanoTime()}.py").toFile()
    scriptFile.parentFile.mkdirs()
    scriptFile.writeText(script)
    val python = venvDir.resolve("bin/python").toString()
    val proc = ProcessBuilder(python, scriptFile.absolutePath, arg.toString())
      .redirectErrorStream(true)
      .start()
    val output = proc.inputStream.bufferedReader().readText()
    val exit = proc.waitFor()
    check(exit == 0) {
      "stats script failed (exit $exit): $output"
    }
    scriptFile.delete()
    val mapper = com.fasterxml.jackson.databind.ObjectMapper()
    val parsed: Map<String, Any?> = mapper.readValue(
      output.lines().last { it.startsWith("{") },
      mapper.typeFactory.constructMapType(Map::class.java, String::class.java, Any::class.java),
    )
    @Suppress("UNCHECKED_CAST")
    val tensorNames = (parsed["tensor_names"] as List<String>)
    @Suppress("UNCHECKED_CAST")
    val tensorStatsRaw = parsed["tensor_stats"] as List<Map<String, Any?>>
    val tensorStats = tensorStatsRaw.map {
      TensorStat(
        name = it["name"] as String,
        nbytes = (it["nbytes"] as Number).toLong(),
        nanCount = (it["nan_count"] as Number).toLong(),
        infCount = (it["inf_count"] as Number).toLong(),
        sha256 = it["sha256"] as String,
      )
    }
    @Suppress("UNCHECKED_CAST")
    val metrics = (parsed["metrics"] as Map<String, Any?>)
      .mapValues { (it.value as Number).toDouble() }
    return Stats(tensorNames, tensorStats, metrics)
  }
}
