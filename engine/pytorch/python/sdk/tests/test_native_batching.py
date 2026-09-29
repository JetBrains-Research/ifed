import json
from pathlib import Path
from typing import Dict, List, NamedTuple

import pytest
import torch
import ifed

from ifed.agent import train
from ifed.compiler import Compiler
from ifed._wire import IFED_MAGIC, payload_of, save_agent_state


class BatchState(NamedTuple):
  mode: int
  observed: float
  order: List[int]


class BatchModel(ifed.FederatedModel):
  def __init__(self):
    super().__init__(flow=ifed.Flow.Train(optimizer=ifed.Optimizer.Sgd(), local_epochs=2, shuffle=False), batch_size=2)
    self.weight = torch.nn.Parameter(torch.ones(1))
    self.mode = 0
    self.observed = 0.0
    self.order = [-1]
    self.original = torch.empty(0)
    self.snapshot = torch.empty(0)
    self.ids = torch.empty(0, dtype=torch.int64)
    self.flags = torch.empty(0, dtype=torch.bool)

  def source(self) -> Dict[str, torch.Tensor]:
    x = torch.arange(20, dtype=torch.float32).reshape(5, 4)
    if self.mode == 1:
      x = x[:, ::2]
    elif self.mode == 2:
      x = x[:, :0]
    elif self.mode == 3:
      x = x[:, 0]
    elif self.mode == 4:
      x = x.reshape(5, 2, 2).transpose(1, 2)
    elif self.mode == 5:
      x = x.to(torch.float64)
    elif self.mode == 6:
      x = x.to(torch.float16)
    elif self.mode == 7:
      x = x.to(torch.bfloat16)
    elif self.mode == 8:
      x.requires_grad_(True)
    elif self.mode == 9:
      x = x.to(self.weight.device)
    elif self.mode == 10:
      x = x.to_sparse()
    self.original = x
    self.snapshot = x.clone()
    self.ids = torch.arange(5)
    self.flags = torch.ones(5, dtype=torch.bool)
    return {'x': x, 'alias': x, 'ids': self.ids, 'flags': self.flags}

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    x = data['x'].to_dense() if data['x'].is_sparse else data['x']
    alias = data['alias'].to_dense() if data['alias'].is_sparse else data['alias']
    assert x.is_contiguous()
    assert alias.is_contiguous()
    expected = data['ids'].float().unsqueeze(1) * 4 + torch.arange(4, device=x.device)
    if self.mode == 1:
      expected = expected[:, ::2]
    elif self.mode == 2:
      expected = expected[:, :0]
    elif self.mode == 3:
      expected = expected[:, 0]
    elif self.mode == 4:
      expected = expected.reshape(-1, 2, 2).transpose(1, 2)
    assert torch.equal(x, expected.to(x.dtype))
    ids: List[int] = data['ids'].cpu().tolist()
    self.order.extend(ids)
    self.observed += float(x.sum())
    before = alias.clone()
    x.add_(1000)
    assert torch.equal(alias, before)
    data['ids'].zero_()
    data['flags'].zero_()
    return alias * self.weight

  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return output.sum()

  def evaluate(self, output: torch.Tensor, data: Dict[str, torch.Tensor], ctx: ifed.EvalContext) -> None:
    pass

  def load(self, state: BatchState) -> None:
    self.mode = state.mode
    self.order.clear()

  def dump(self) -> BatchState:
    if self.original.is_sparse:
      assert torch.equal(self.original.to_dense(), self.snapshot.to_dense())
    else:
      assert torch.equal(self.original, self.snapshot)
    assert torch.equal(self.ids, torch.arange(5))
    assert bool(self.flags.all())
    return BatchState(self.mode, self.observed, self.order)


@pytest.fixture(scope='module')
def compiled(tmp_path_factory):
  return Compiler(output_dir=str(tmp_path_factory.mktemp('native-batching'))).compile(model=BatchModel)


def execute(compiled, directory, mode, flow, batch=2, device='cpu', shuffle=False):
  config = json.loads(Path(compiled.config_json).read_text())
  config['batch_size'] = batch
  config['flow']['shuffle'] = shuffle
  if flow == 'evaluate':
    config['flow'] = {'kind': 'evaluate'}
  elif flow == 'holdout':
    config['flow']['evaluate'] = {'stage': 7, 'dataset_frac': 0.4}
  config_path = directory / 'config.json'
  config_path.write_text(json.dumps(config))
  state = directory / 'input.state'
  save_agent_state(BatchState(mode, 0.0, []), str(state), str(Path(compiled.server_dir) / 'state_codec.pt'))
  output = directory / 'output.state'
  train(compiled.model_pt, str(config_path), str(state), str(directory), str(output), device=device)
  return torch._C._pickle_load_obj(payload_of(str(output), IFED_MAGIC))


@pytest.mark.parametrize('mode', range(9))
@pytest.mark.parametrize('flow', ['train', 'evaluate', 'holdout'])
@pytest.mark.parametrize('batch', [2, -1])
@pytest.mark.parametrize('threads', [1, 2])
def test_sequential_batches_preserve_values_order_and_mutation_isolation(compiled, tmp_path, mode, flow, batch, threads):
  previous = torch.get_num_threads()
  try:
    torch.set_num_threads(threads)
    result = execute(compiled, tmp_path, mode, flow, batch)
  finally:
    torch.set_num_threads(previous)
  order = {'train': list(range(5)) * 2, 'evaluate': list(range(5)),
           'holdout': [3, 4, 0, 1, 2, 3, 4, 0, 1, 2, 3, 4, 3, 4]}[flow]
  x = torch.arange(20, dtype=torch.float32).reshape(5, 4)
  x = [x, x[:, ::2], x[:, :0], x[:, 0], x.reshape(5, 2, 2).transpose(1, 2),
       x.double(), x.half(), x.bfloat16(), x][mode]
  assert tuple(result) == (mode, float(x[order].double().sum()), order)


def test_shuffled_batches_preserve_values_and_mutation_isolation(compiled, tmp_path):
  result = execute(compiled, tmp_path, 1, 'train', shuffle=True)
  assert sorted(result[2][:5]) == sorted(result[2][5:]) == list(range(5))
  assert result[1] == float(torch.arange(20).reshape(5, 4)[:, ::2].sum()) * 2


@pytest.mark.parametrize('device', ['cuda', 'mps'])
@pytest.mark.parametrize('mode', [0, 1, 9])
def test_sequential_device_transfer_preserves_mutation_isolation(compiled, tmp_path, device, mode):
  available = torch.cuda.is_available() if device == 'cuda' else torch.backends.mps.is_available()
  if not available:
    pytest.skip(f'{device} unavailable')
  result = execute(compiled, tmp_path, mode, 'holdout', device=device)
  order = [3, 4, 0, 1, 2, 3, 4, 0, 1, 2, 3, 4, 3, 4]
  x = torch.arange(20, dtype=torch.float32).reshape(5, 4)
  if mode == 1:
    x = x[:, ::2]
  assert tuple(result) == (mode, float(x[order].double().sum()), order)


def test_sequential_strided_fields_avoid_index_gather(compiled, tmp_path):
  with torch.profiler.profile(activities=[torch.profiler.ProfilerActivity.CPU], record_shapes=True) as profile:
    execute(compiled, tmp_path, 1, 'holdout')
  gathers = [event for event in profile.events() if event.name == 'aten::index_select']
  assert gathers
  assert all(event.input_shapes[0] == [5] for event in gathers)


@pytest.mark.parametrize('flow', ['train', 'evaluate'])
def test_sparse_source_preserves_existing_gather_behavior(compiled, tmp_path, flow):
  result = execute(compiled, tmp_path, 10, flow)
  order = list(range(5)) * (2 if flow == 'train' else 1)
  assert tuple(result) == (10, float(torch.arange(20).reshape(5, 4)[order].sum()), order)
