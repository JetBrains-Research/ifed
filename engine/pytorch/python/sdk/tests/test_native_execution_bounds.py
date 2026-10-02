import copy
import json
import subprocess
import sys
from pathlib import Path
from typing import Dict, NamedTuple

import pytest
import torch
import ifed

from ifed.compiler import Compiler
from ifed._wire import save_agent_state


class BoundaryState(NamedTuple):
  rows: int
  mode: int
  trained: int
  evaluated: int


class BoundaryModel(ifed.FederatedModel):
  def __init__(self):
    super().__init__(flow=ifed.Flow.Train(optimizer=ifed.Optimizer.Sgd()), batch_size=None)
    self.weight = torch.nn.Parameter(torch.ones(1))
    self.rows = 0
    self.mode = 0
    self.trained = 0
    self.evaluated = 0

  def source(self) -> Dict[str, torch.Tensor]:
    x = torch.ones(self.rows)
    if self.mode == 1:
      return {"scalar": torch.tensor(12345.0), "x": x}
    if self.mode == 2:
      return {"x": x, "scalar": torch.tensor(12345.0)}
    if self.mode == 3:
      return {}
    if self.mode == 4:
      return {"x": x, "y": x[:0]}
    if self.mode == 5:
      print("user source output")
    return {"x": x}

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return data["x"] * self.weight

  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    self.trained += output.size(0)
    return output.sum()

  def evaluate(self, output: torch.Tensor, data: Dict[str, torch.Tensor], ctx: ifed.EvalContext) -> None:
    self.evaluated += output.size(0)

  def load(self, state: BoundaryState) -> None:
    self.rows = state.rows
    self.mode = state.mode
    self.trained = 0
    self.evaluated = 0

  def dump(self) -> BoundaryState:
    return BoundaryState(self.rows, self.mode, self.trained, self.evaluated)


class NoEvaluateModel(ifed.FederatedModel):
  def __init__(self):
    super().__init__(flow=ifed.Flow.Evaluate(), batch_size=2)
    self.rows = 0
    self.evaluated = 0

  def source(self) -> Dict[str, torch.Tensor]:
    return {"x": torch.ones(self.rows)}

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return data["x"]

  def load(self, state: BoundaryState) -> None:
    self.rows = state.rows
    self.evaluated = 0

  def dump(self) -> BoundaryState:
    return BoundaryState(self.rows, 0, 0, self.evaluated)


class EvaluationModel(NoEvaluateModel):
  def evaluate(self, output: torch.Tensor, data: Dict[str, torch.Tensor], ctx: ifed.EvalContext) -> None:
    self.evaluated += output.size(0)


class EvaluationWithLossMissingEvaluate(NoEvaluateModel):
  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return output.sum()


class TrainingWithoutEvaluate(EvaluationWithLossMissingEvaluate):
  def __init__(self):
    super().__init__()
    ifed.FederatedModel.__init__(self, flow=ifed.Flow.Train(optimizer=ifed.Optimizer.Sgd()))


class TrainingWithEvaluationMissingEvaluate(EvaluationWithLossMissingEvaluate):
  def __init__(self):
    super().__init__()
    ifed.FederatedModel.__init__(self, flow=ifed.Flow.Train(
      optimizer=ifed.Optimizer.Sgd(),
      evaluate=ifed.TrainEvaluate(stage=ifed.EvalStage.AFTER_TRAIN, dataset_frac=0.2),
    ))


class NoLossTrainingModel(EvaluationModel):
  def __init__(self):
    super().__init__()
    ifed.FederatedModel.__init__(self, flow=ifed.Flow.Train(optimizer=ifed.Optimizer.Sgd()))


class NoForwardEvaluationModel(EvaluationModel):
  forward = torch.nn.Module.forward


@pytest.fixture(scope="module")
def evaluation_compiled(tmp_path_factory):
  path = tmp_path_factory.mktemp("native-evaluation-contract")
  return Compiler(output_dir=str(path)).compile(model=EvaluationModel)


def test_evaluation_without_loss_compiles_and_runs(evaluation_compiled, tmp_path):
  assert not hasattr(torch.jit.load(evaluation_compiled.model_pt), 'loss')
  assert run_native(evaluation_compiled, tmp_path, rows=5) == {'state': [5, 0, 0, 5]}


@pytest.mark.parametrize('model,message', [
  (NoEvaluateModel, r'Flow.Evaluate\(\).*requires.*evaluate'),
  (EvaluationWithLossMissingEvaluate, r'Flow.Evaluate\(\).*requires.*evaluate'),
  (NoLossTrainingModel, r'loss\(\)'),
  (TrainingWithEvaluationMissingEvaluate, r'Flow.Train\(evaluate=.*requires.*evaluate'),
  (NoForwardEvaluationModel, r'forward\(\)'),
])
def test_compiler_rejects_missing_flow_methods(tmp_path, model, message):
  with pytest.raises(ValueError, match=message):
    Compiler(output_dir=str(tmp_path)).compile(model=model)


def test_training_without_evaluation_does_not_require_evaluate(tmp_path):
  compiled = Compiler(output_dir=str(tmp_path)).compile(model=TrainingWithoutEvaluate)
  assert not hasattr(torch.jit.load(compiled.model_pt), 'evaluate')


def test_native_training_rejects_evaluation_model_without_loss(evaluation_compiled, tmp_path):
  result = run_native(evaluation_compiled, tmp_path, rows=5, flow=train_flow())
  assert result['reason'] == 'MODEL_CONTRACT_INVALID'
  assert result['stage'] == 'SOURCE_PREPARATION'


@pytest.mark.parametrize('flow', [{'kind': 'evaluate'}, {'kind': 'train',
  'optimizer': {'type': 'sgd', 'lr': 0.01}, 'evaluate': {'stage': 4, 'dataset_frac': 0.2}}])
def test_native_evaluation_rejects_missing_evaluate(compiled, tmp_path, flow):
  model = torch.jit.load(compiled.model_pt)
  # Save only the methods reachable from the explicitly preserved entry points.
  model.eval()
  model = torch.jit.freeze(model, preserved_attrs=['source_entry', 'load', 'dump', 'loss'])
  assert not hasattr(model, 'evaluate')
  model_path = tmp_path / 'without-evaluate.pt'
  model.save(str(model_path))
  without_evaluate = copy.copy(compiled)
  without_evaluate.model_pt = str(model_path)
  result = run_native(without_evaluate, tmp_path, rows=5, flow=flow)
  assert result['reason'] == 'MODEL_CONTRACT_INVALID'
  assert result['stage'] == 'SOURCE_PREPARATION'


@pytest.fixture(scope="module")
def compiled(tmp_path_factory):
  path = tmp_path_factory.mktemp("native-execution-bounds")
  return Compiler(output_dir=str(path)).compile(model=BoundaryModel)


RUN = '''
import json, sys
from pathlib import Path
from ifed.agent import train
from ifed._failures import AgentExecutionError
from ifed._wire import IFED_MAGIC, payload_of
import torch
model, config, state, directory, output, progress = sys.argv[1:]
try:
  if progress == 'sdk':
    train(model, config, state, directory, output)
  else:
    from ifed_agent_abi import get_library
    lib = get_library()
    args = [value.encode('utf-8') for value in (model, config, state, directory, output, 'cpu')]
    for enabled in json.loads(progress):
      print('BEGIN', enabled, flush=True)
      assert lib.pytorch_train(*args, enabled, 0) == 0
      print('END', enabled, flush=True)
except AgentExecutionError as error:
  assert not Path(output).exists()
  print(json.dumps({'reason': error.reason, 'stage': error.stage, 'context': error.context, 'message': str(error)}))
else:
  print(json.dumps({'state': list(torch._C._pickle_load_obj(payload_of(output, IFED_MAGIC)))}))
'''


def run_native_process(compiled, tmp_path, *, rows=0, mode=0, batch=-1, flow=None, progress="sdk"):
  config = json.loads(Path(compiled.config_json).read_text())
  config['batch_size'] = batch
  if flow is not None:
    config['flow'] = flow
  config_file = tmp_path / 'config.json'
  config_file.write_text(json.dumps(config))
  state_file = tmp_path / 'input.state'
  save_agent_state(BoundaryState(rows, mode, 0, 0), str(state_file), str(Path(compiled.server_dir) / 'state_codec.pt'))
  output = tmp_path / 'output.state'
  output.unlink(missing_ok=True)
  result = subprocess.run([sys.executable, '-c', RUN, compiled.model_pt, str(config_file), str(state_file),
                           str(tmp_path), str(output), progress], capture_output=True, text=True, timeout=20)
  assert result.returncode == 0, result.stderr
  return result


def run_native(compiled, tmp_path, **kwargs):
  result = run_native_process(compiled, tmp_path, **kwargs)
  return json.loads(result.stdout.strip().splitlines()[-1])


def train_flow(**changes):
  return {'kind': 'train', 'optimizer': {'type': 'sgd', 'lr': 0.01}, **changes}


def holdout(fraction=0.2):
  return train_flow(evaluate={'stage': 4, 'dataset_frac': fraction})


@pytest.mark.parametrize('flow', [train_flow(), holdout(), {'kind': 'evaluate'}])
@pytest.mark.parametrize('batch', [-1, 2])
def test_zero_rows_fail_before_execution_with_safe_context(compiled, tmp_path, flow, batch):
  result = run_native(compiled, tmp_path, flow=flow, batch=batch)
  assert result['reason'] == 'SOURCE_EMPTY'
  assert result['stage'] == 'SOURCE_PREPARATION'
  assert result['context']['fields'] == [
    {'field': {'kind': 'SOURCE_OUTPUT', 'dataset': None, 'name': 'x'}, 'expected': None,
     'actual': {'dtype': 'FLOAT32', 'shape': [0]}}]


@pytest.mark.parametrize('mode,reason', [(1, 'SOURCE_RANK_INVALID'), (2, 'SOURCE_RANK_INVALID'),
                                        (3, 'SOURCE_EMPTY'), (4, 'SOURCE_ROW_COUNT_MISMATCH')])
def test_source_shape_failures_precede_optimizer_creation(compiled, tmp_path, mode, reason):
  result = run_native(compiled, tmp_path, rows=2, mode=mode,
                      flow=train_flow(optimizer={'type': 'sgd', 'lr': -1.0}))
  assert result['reason'] == reason
  assert result['stage'] == 'SOURCE_PREPARATION'
  assert '12345' not in result['message']
  if mode in (1, 2):
    scalar = next(item for item in result['context']['fields'] if item['field']['name'] == 'scalar')
    assert scalar['actual'] == {'dtype': 'FLOAT32', 'shape': []}


@pytest.mark.parametrize('rows,fraction', [(1, 0.2), (1, 0.99), (2, 1e-300)])
def test_holdout_requires_nonempty_partitions(compiled, tmp_path, rows, fraction):
  result = run_native(compiled, tmp_path, rows=rows, flow=holdout(fraction))
  assert result['reason'] == 'INSUFFICIENT_ROWS_FOR_HOLDOUT'
  assert result['stage'] == 'SOURCE_PREPARATION'
  assert result['context']['fields'][0]['actual']['shape'] == [rows]


@pytest.mark.parametrize('batch', [0, -2, True, 1.5, 'PRIVATE_SENTINEL', None, 2**63, -(2**63)-1])
def test_native_batch_configuration_is_strict(compiled, tmp_path, batch):
  result = run_native(compiled, tmp_path, rows=2, batch=batch)
  assert result['reason'] == 'INVALID_CONFIGURATION'
  assert 'PRIVATE_SENTINEL' not in result['message']


@pytest.mark.parametrize('epochs', [0, -1, True, 1.5, 2**31, 2**64])
def test_native_epochs_are_positive_supported_integers(compiled, tmp_path, epochs):
  result = run_native(compiled, tmp_path, rows=2, flow=train_flow(local_epochs=epochs))
  assert result['reason'] == 'INVALID_CONFIGURATION'


def test_native_gradient_only_training_requires_one_epoch(compiled, tmp_path):
  result = run_native(compiled, tmp_path, rows=2, flow=train_flow(optimizer=None, local_epochs=2))
  assert result['reason'] == 'INVALID_CONFIGURATION'


@pytest.mark.parametrize('stage,fraction', [(1.5, 0.2), (2**32+4, 0.2), (True, 0.2),
                                           (4, True), (4, 0), (4, 1), (4, 'PRIVATE_SENTINEL')])
def test_native_holdout_configuration_is_strict(compiled, tmp_path, stage, fraction):
  result = run_native(compiled, tmp_path, rows=2,
                      flow=train_flow(evaluate={'stage': stage, 'dataset_frac': fraction}))
  assert result['reason'] == 'INVALID_CONFIGURATION'
  assert 'PRIVATE_SENTINEL' not in result['message']


@pytest.mark.parametrize('rows,batch,flow,trained,evaluated', [
  (1, -1, train_flow(), 1, 0),
  (1, -1, {'kind': 'evaluate'}, 0, 1),
  (2, -1, holdout(), 1, 1),
  (10, -1, holdout(), 8, 2),
  (2, 1, holdout(0.99), 1, 1),
  (3, 2, train_flow(local_epochs=2), 6, 0),
  (3, 2**63-1, train_flow(), 3, 0),
  (3, 2**63-1, holdout(), 2, 1),
  (3, 2**63-1, {'kind': 'evaluate'}, 0, 3),
  (3, 2, train_flow(optimizer=None), 3, 0),
])
def test_valid_execution_boundaries(compiled, tmp_path, rows, batch, flow, trained, evaluated):
  result = run_native(compiled, tmp_path, rows=rows, batch=batch, flow=flow)
  assert result == {'state': [rows, 0, trained, evaluated]}


@pytest.mark.parametrize('mode', [0, 3])
def test_collect_preserves_empty_results(compiled, tmp_path, mode):
  result = run_native(compiled, tmp_path, rows=0, mode=mode, flow={'kind': 'collect'})
  assert result == {'state': [0, mode, 0, 0]}


def test_native_progress_is_selected_per_call(compiled, tmp_path):
  result = run_native_process(compiled, tmp_path, rows=2, progress='[0, 1, 0]')
  before, enabled = result.stdout.split('BEGIN 1\n')
  enabled, after = enabled.split('END 1\n')
  assert '[ifed] train epoch' not in before + after
  assert '[ifed] train epoch 0/1 done: 1 batches, 2 records,' in enabled


def test_sdk_training_disables_native_progress(compiled, tmp_path):
  result = run_native_process(compiled, tmp_path, rows=2)
  assert '[ifed] train epoch' not in result.stdout
  assert json.loads(result.stdout) == {'state': [2, 0, 2, 0]}


def test_sdk_training_preserves_scripted_user_output(compiled, tmp_path):
  result = run_native_process(compiled, tmp_path, rows=2, mode=5)
  assert 'user source output' in result.stdout
  assert '[ifed] train epoch' not in result.stdout
