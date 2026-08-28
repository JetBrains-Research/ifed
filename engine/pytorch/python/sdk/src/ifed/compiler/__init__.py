"""IFED plan compiler — transforms plan.py into TorchScript artifacts."""

from ifed.compiler.compiler import CompileResult, Compiler
from ifed.compiler.plan import _load_plan, detect

__all__ = ["CompileResult", "Compiler", "LoadedPlan", "compile_plan", "detect", "load", "report"]


class LoadedPlan:
  """A plan read off disk: the objects the Compiler needs, plus where they came from."""

  def __init__(self, model, plan_dir, callbacks, init, export):
    self.model = model
    self.plan_dir = plan_dir
    self.callbacks = callbacks
    self.init = init
    self.export = export


def load(*sources: str) -> LoadedPlan:
  """Resolve paths to objects. The only place that reads a plan's layout."""
  from ifed._callbacks import resolve as resolve_callbacks

  modules, plan_dir = _load_plan(*sources)
  return LoadedPlan(
    model=detect(modules),
    plan_dir=plan_dir,
    callbacks=resolve_callbacks(modules),
    init=_first(modules, "init"),
    export=_first(modules, "export"),
  )


def _first(modules, name):
  for module in modules:
    fn = getattr(module, name, None)
    if callable(fn):
      return fn
  return None


def compile_plan(
  *sources: str,
  output_dir: str,
  input_dir: str | None = None,
  prepare=None,
  aggregate=None,
  finalize=None,
) -> CompileResult:
  """Directory mode: read a plan off disk, then hand the objects to the Compiler.

  Everything filesystem-shaped lives here, so the Compiler itself never infers anything
  from layout — the plan directory simply becomes its assets directory.
  """
  plan = load(*sources)
  overrides = {"prepare": prepare, "aggregate": aggregate, "finalize": finalize}
  callbacks = {**plan.callbacks, **{k: v for k, v in overrides.items() if v is not None}}
  result = Compiler(
    output_dir=output_dir, assets_dir=plan.plan_dir, input_dir=input_dir,
  ).compile(model=plan.model, init=plan.init, **callbacks)
  report(result)
  return result


def report(result: CompileResult) -> None:
  """What a compile produced, for whoever drove it."""
  print(f"Output model path: {result.model_pt}")
  print(f"Output config path: {result.config_json}")
  if result.init_state:
    print(f"Output init state: {result.init_state}")
  print("Compilation successful!")
