import torch
import torch.nn as nn
import sys
import tempfile
import zipfile
from pathlib import Path
from typing import Dict, List, NamedTuple
from ifed import Dataset, Float, FederatedModel, Flow, Optimizer, MetricsBundle, load_params, dump_params


class AgentState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: MetricsBundle


class Diag(Dataset):
  x = Float()
  y = Float()


class DiagModel(FederatedModel):
  def __init__(self):
    super().__init__(
      flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1),
      batch_size=2,
    )
    self.w = nn.Parameter(torch.ones(1))
    self.b = nn.Parameter(torch.zeros(1))

  def source(self, diag: Diag) -> Dict[str, torch.Tensor]: return diag.tensors()
  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor: return data['x'].float() * self.w + self.b
  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return torch.nn.functional.mse_loss(output, data['y'])

  def load(self, state: AgentState) -> None: load_params(state.params)
  def dump(self) -> AgentState:
    # One SGD step on x=1, y=2 must update both parameters by 0.02.
    if not torch.allclose(self.w, torch.full_like(self.w, 1.02), rtol=1e-5, atol=1e-6):
      raise RuntimeError("PyTorch diagnostic: unexpected weight after training")
    if not torch.allclose(self.b, torch.full_like(self.b, 0.02), rtol=1e-5, atol=1e-6):
      raise RuntimeError("PyTorch diagnostic: unexpected bias after training")
    sc: Dict[str, float] = {}
    hist: Dict[str, List[float]] = {}
    return AgentState(params=dump_params(), metrics=MetricsBundle(scalars=sc, histograms=hist))


def compile(output_dir: str):
  from ifed.compiler import compile_plan
  from ifed._wire import CODEC_NAME
  from ifed.phases import save_agent_state

  out = Path(output_dir)
  out.mkdir(parents=True, exist_ok=True)
  with tempfile.TemporaryDirectory(prefix="ifed-diag-compile-") as tmp:
    build_dir = Path(tmp) / "build"
    compile_plan(str(Path(__file__).resolve()), output_dir=str(build_dir))

    agent_dir = build_dir / "agent"
    plan_zip = out / "pytorch-diag-plan.zip"
    with zipfile.ZipFile(plan_zip, "w", compression=zipfile.ZIP_DEFLATED) as zf:
      zf.write(agent_dir / "model.pt", "model.pt")
      zf.write(agent_dir / "config.json", "config.json")

    # written through the compiled codec, so it must happen before tmp is removed
    state = AgentState(params=dict(DiagModel().state_dict()), metrics=MetricsBundle(scalars={}, histograms={}))
    save_agent_state(state, str(out / "input-state.pt"), str(build_dir / "server" / CODEC_NAME))


def main(argv: list[str] | None = None):
  args = sys.argv[1:] if argv is None else argv
  if not args:
    from ifed.player import play_agent

    state = AgentState(params=dict(DiagModel().state_dict()), metrics=MetricsBundle(scalars={}, histograms={}))
    data = [{"x": torch.tensor(1.0), "y": torch.tensor(2.0)}]
    result = play_agent(__file__, state, ("Diag", data))
    print(f"params: {list(result.params.keys())}")
    return
  if args[0] == "compile":
    if len(args) != 2:
      raise SystemExit("Usage: plan.py compile <output-dir>")
    compile(args[1])
    return
  raise SystemExit(f"Unknown command: {args[0]}")


if __name__ == "__main__":
  main()
