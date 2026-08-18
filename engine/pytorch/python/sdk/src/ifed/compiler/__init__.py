"""IFED plan compiler — transforms plan.py into TorchScript artifacts."""

from ifed.compiler.compiler import CompileResult, Compiler
from ifed.compiler.plan import _load_plan, detect

__all__ = ["CompileResult", "Compiler", "compile_plan", "detect"]


def compile_plan(
  *sources: str,
  output_dir: str,
  seed_dir: str | None = None,
  prepare=None,
  aggregate=None,
  finalize=None,
) -> CompileResult:
  """Directory mode: read a plan off disk, then hand the objects to the Compiler.

  Everything filesystem-shaped lives here, so the Compiler itself never infers anything
  from layout — the plan directory simply becomes its assets directory.
  """
  from ifed._callbacks import resolve as resolve_callbacks

  loaded, plan_dir = _load_plan(*sources)
  model = detect(loaded)
  callbacks = resolve_callbacks(loaded, prepare=prepare, aggregate=aggregate, finalize=finalize)
  result = Compiler(output_dir=output_dir, assets_dir=plan_dir, seed_dir=seed_dir).compile(
    model=model,
    init=_discover_init(loaded),
    **callbacks,
  )
  print(f"Output model path: {result.model_pt}")
  print(f"Output config path: {result.config_json}")
  if result.init_state:
    print(f"Output init state: {result.init_state}")
  print("Compilation successful!")
  return result


def _discover_init(loaded):
  for module in loaded:
    fn = getattr(module, "init", None)
    if callable(fn):
      return fn
  return None
