"""PyTorch-specific plan compilation.

This module owns the dependencies that turn a PyTorch model and server
callbacks into IFED artifacts. The returned plan is deliberately independent
of any population, task policy, client transport, or execution lifecycle.
"""

import os
import tempfile
from dataclasses import dataclass, field
from pathlib import Path
from typing import Optional

from ifed_client._bundle import (
  build_agent_plan,
  build_server_plan,
  compile_model,
  resolve_callbacks,
  result_class_of,
)


@dataclass(frozen=True)
class CompiledPlan:
  """Locally compiled PyTorch artifacts and their server-state result codec."""

  engine: str = field(default="PYTORCH", init=False)
  work_dir: Path
  agent_plan: Path
  server_plan: Path
  config_json: Path
  result_cls: Optional[type]


def compile(
  model,
  *,
  init=None,
  prepare=None,
  aggregate=None,
  finalize=None,
  extra_requirements=(),
  work_dir: Optional[str] = None,
) -> CompiledPlan:
  """Compile a PyTorch model and package its agent and server artifacts.

  Args:
    model: An ``ifed.FunctionalModel`` or a path to a PyTorch plan source.
    init/prepare/aggregate/finalize: Server callbacks. Omitted callbacks use
      the FunctionalModel defaults.
    extra_requirements: Additional packages for the executor task environment.
    work_dir: Optional directory for generated artifacts. When omitted, a
      private temporary directory is created and retained by the plan.

  Returns:
    A local :class:`CompiledPlan`. Pass it to a client task specification to
    upload and execute it; compilation itself performs no network I/O.
  """
  callbacks = resolve_callbacks(
    model, init=init, prepare=prepare, aggregate=aggregate, finalize=finalize
  )
  output_dir = (Path(work_dir) if work_dir is not None else Path(
    tempfile.mkdtemp(prefix="ifed-pytorch-")
  )).resolve()
  output_dir.mkdir(parents=True, exist_ok=True)
  caller_dir = Path.cwd()
  try:
    model_pt, config_json = compile_model(model, str(output_dir))
  finally:
    # The lower-level compiler changes into the generated plan directory to
    # resolve imports. Compilation must not leak that global process state to
    # a caller that creates a Client afterwards.
    os.chdir(caller_dir)
  agent_plan = output_dir / "agent-plan.zip"
  server_plan = output_dir / "server-plan.zip"
  build_agent_plan(model_pt, config_json, str(agent_plan))
  build_server_plan(callbacks, str(server_plan), extra_requirements)
  return CompiledPlan(
    work_dir=output_dir,
    agent_plan=agent_plan,
    server_plan=server_plan,
    config_json=Path(config_json),
    result_cls=result_class_of(callbacks),
  )