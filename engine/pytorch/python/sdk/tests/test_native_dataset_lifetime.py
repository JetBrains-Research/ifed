import json
from pathlib import Path
from typing import Dict, NamedTuple

import pytest
import torch
from safetensors.torch import save_file

import ifed
from ifed.agent import train
from ifed.compiler import Compiler
from ifed._wire import IFED_MAGIC, payload_of, save_agent_state


class LifetimeRows(ifed.Dataset):
  x = ifed.Float(4)
  unused = ifed.Float(1024)


class LifetimeState(NamedTuple):
  mode: int
  observed: float
  retained: float
  nulls: int


class LifetimeModel(ifed.FederatedModel):
  def __init__(self):
    super().__init__(flow=ifed.Flow.Train(optimizer=ifed.Optimizer.Sgd(), local_epochs=2), batch_size=2)
    self.weight = torch.nn.Parameter(torch.ones(1))
    self.mode = 0
    self.observed = 0.0
    self.saved = torch.empty(0)
    self.saved_mask = torch.empty(0, dtype=torch.bool)

  def source(self, data: LifetimeRows) -> Dict[str, torch.Tensor]:
    x = data.x.tensor()
    if self.mode == 0:
      return {'x': x}
    if self.mode == 1:
      return {'x': x[:, ::2]}
    if self.mode == 2:
      return {'x': x + 10}
    if self.mode == 3:
      self.saved = x[:, 1:]
      self.saved_mask = data.x.is_null()
      return {'x': x + 10}
    return {'x': data.x.is_null().unsqueeze(1)}

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    self.observed += float(data['x'].sum())
    return data['x'] * self.weight

  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return output.mean()

  def evaluate(self, output: torch.Tensor, data: Dict[str, torch.Tensor], ctx: ifed.EvalContext) -> None:
    pass

  def load(self, state: LifetimeState) -> None:
    self.mode = state.mode
    self.observed = 0.0

  def dump(self) -> LifetimeState:
    return LifetimeState(self.mode, self.observed, float(self.saved.sum()), int(self.saved_mask.sum()))


@pytest.fixture(scope='module')
def compiled(tmp_path_factory):
  return Compiler(output_dir=str(tmp_path_factory.mktemp('dataset-lifetime'))).compile(model=LifetimeModel)


def prepare(compiled, directory, mode, flow=None, rows=4):
  config = json.loads(Path(compiled.config_json).read_text())
  if flow is not None:
    config['flow'] = flow
  config_path = directory / 'config.json'
  config_path.write_text(json.dumps(config))
  state = directory / 'input.state'
  save_agent_state(LifetimeState(mode, 0.0, 0.0, 0), str(state),
                   str(Path(compiled.server_dir) / 'state_codec.pt'))
  x = torch.arange(rows * 4, dtype=torch.float32).reshape(rows, 4)
  mask = torch.arange(rows) % 2 == 0
  save_file({'x': x, 'unused': torch.ones(rows, 1024), 'x.__null__': mask},
            str(directory / 'LifetimeRows.safetensors'), metadata={'null_columns': 'x'})
  return config_path, state, x, mask


@pytest.mark.parametrize('mode', range(5))
@pytest.mark.parametrize('flow', ['train', 'evaluate', 'collect'])
def test_source_and_model_references_survive_dataset_release(compiled, tmp_path, mode, flow):
  config_path, state, x, mask = prepare(compiled, tmp_path, mode,
                                       None if flow == 'train' else {'kind': flow})
  output = tmp_path / 'output.state'
  for _ in range(2):
    train(compiled.model_pt, str(config_path), str(state), str(tmp_path), str(output))
    result = torch._C._pickle_load_obj(payload_of(str(output), IFED_MAGIC))
    expected = [x, x[:, ::2], x + 10, x + 10, mask.float().unsqueeze(1)][mode]
    passes = {'train': 2, 'evaluate': 1, 'collect': 0}[flow]
    assert tuple(result) == (mode, float(expected.sum()) * passes,
                             float(x[:, 1:].sum()) if mode == 3 else 0.0,
                             int(mask.sum()) if mode == 3 else 0)


def test_unused_column_is_freed_before_training(compiled, tmp_path):
  from ifed_agent_abi import get_library
  from ifed_agent_abi._bindings import pytorch_stage_observer

  config, state, x, _ = prepare(compiled, tmp_path, 2, rows=257)
  library = get_library()

  @pytorch_stage_observer
  def observe(stage, context):
    with torch.profiler.record_function('stage:' + stage.decode()):
      pass

  library.pytorch_set_stage_observer(observe, None)
  try:
    with torch.profiler.profile(activities=[torch.profiler.ProfilerActivity.CPU], profile_memory=True) as profile:
      train(compiled.model_pt, str(config), str(state), str(tmp_path), str(tmp_path / 'output.state'))
  finally:
    library.pytorch_set_stage_observer(pytorch_stage_observer(), None)
  events = profile.events()
  source = next(event.time_range.start for event in events if event.name == 'stage:SOURCE_PREPARATION')
  training = next(event.time_range.start for event in events if event.name == 'stage:TRAINING')
  unused_bytes = x.shape[0] * 1024 * x.element_size()
  assert any(event.name == '[memory]' and event.cpu_memory_usage == -unused_bytes
             and source < event.time_range.start < training for event in events)
