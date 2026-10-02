import re
from pathlib import Path
from typing import Dict

import torch
import ifed

import pytest

from ifed._failures import AgentExecutionError, REASONS, STAGES, diagnostic_counts
from ifed._progress import _Snapshot


def test_catalog_matches_jvm():
  root = next(p for p in Path(__file__).resolve().parents if (p / '.git').exists())
  source = (root / 'engine/api/common/src/main/kotlin/ExecutionFailure.kt').read_text()
  reasons = re.findall(r'  ([A-Z_]+)\("([^"]+)", "([^"]*)"\)', source)
  stages = re.findall(r'  ([A-Z_]+)\("([^"]*)"\)', source)
  assert REASONS == {code: (description, hint) for code, description, hint in reasons}
  assert STAGES == dict(stages)


def test_unknown_codes_and_private_text_are_not_displayed():
  reports = [
    {'reason': 'SOURCE_ROW_COUNT_MISMATCH', 'stage': 'SOURCE_PREPARATION', 'count': 2,
     'description': 'PRIVATE_SENTINEL', 'hint': '/private/path'},
    {'reason': 'PRIVATE_SENTINEL', 'stage': 'PRIVATE_SENTINEL', 'count': 1},
    {'reason': [], 'stage': {}, 'count': 1},
    {'reason': 'UNKNOWN', 'stage': 'UNKNOWN', 'count': True},
    None,
  ]
  counts = diagnostic_counts(reports)
  assert len(counts) == 2
  assert sum(count for _, count in counts) == 4
  snapshot = _Snapshot('task', 'Failed', warnings=(('INVALID_CONFIG', 2),), diagnostics=counts)
  for rendered in (snapshot.text(), snapshot.html(1, True)):
    assert 'PRIVATE_SENTINEL' not in rendered
    assert '/private/path' not in rendered
    assert 'Source preparation' in rendered
    assert 'Ensure all source outputs describe the same records.' in rendered
  error = AgentExecutionError('PRIVATE_SENTINEL', 'PRIVATE_SENTINEL')
  assert error.reason == error.stage == 'UNKNOWN'
  assert 'PRIVATE_SENTINEL' not in str(error)



class DiagnosticRecords(ifed.Dataset):
  value = ifed.Float()


class DiagnosticNet(torch.nn.Module):
  def __init__(self):
    super().__init__()
    self.weight = torch.nn.Parameter(torch.ones(1))

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return x * self.weight


def invalid_tokenizer_source(data: DiagnosticRecords) -> Dict[str, torch.Tensor]:
  tokenizer = torch.classes.ifed.Tokenizer("PRIVATE_SENTINEL", 4)
  x = data.value.tensor() + float(tokenizer.vocab_size())
  return {"x": x, "y": x}


def spoofed_error_source(data: DiagnosticRecords) -> Dict[str, torch.Tensor]:
  if data.value.tensor().numel() > 0:
    raise RuntimeError("SOURCE_ROW_COUNT_MISMATCH WORKER_OOM_KILLED PRIVATE_SENTINEL")
  return {"x": data.value.tensor(), "y": data.value.tensor()}


@pytest.mark.parametrize("source,reason", [
  (invalid_tokenizer_source, "TOKENIZER_CONFIG_INVALID"),
  (spoofed_error_source, "UNKNOWN"),
])
def test_native_torchscript_failure_is_typed_and_private(source, reason):
  plan = ifed.build_train(net=DiagnosticNet(), source=source, target="y", loss=ifed.Loss.mse)
  store = ifed.LocalDatastore(datasets=[ifed.BuiltInDataset("DiagnosticRecords", [{"value": 7.0}])])
  with pytest.raises(AgentExecutionError) as caught:
    with ifed.submit(plan, store, iterations=1) as task:
      task.wait()
      task.result()
  error = caught.value
  assert error.reason == reason
  assert error.stage == "SOURCE_PREPARATION"
  assert "PRIVATE_SENTINEL" not in str(error)
  assert "DiagnosticRecords" not in str(error)
  if source is invalid_tokenizer_source:
    import inspect
    lines, start = inspect.getsourcelines(source)
    line = start + next(i for i, text in enumerate(lines) if 'torch.classes.ifed.Tokenizer' in text)
    assert error.context['location']['function'] == source.__name__
    assert error.context['location']['line'] == line


def mismatched_source(data: DiagnosticRecords) -> Dict[str, torch.Tensor]:
  x = data.value.tensor()
  return {"x": x, "y": x[:1]}


def dynamic_key_source(data: DiagnosticRecords) -> Dict[str, torch.Tensor]:
  key = "secret_" + str(int(data.value.tensor()[0].item()))
  return {key: data.value.tensor(), "x": data.value.tensor(), "y": data.value.tensor()[:1]}


def _run_failure(source):
  plan = ifed.build_train(net=DiagnosticNet(), source=source, target="y", loss=ifed.Loss.mse)
  store = ifed.LocalDatastore(datasets=[ifed.BuiltInDataset("DiagnosticRecords", [{"value": 7.0}, {"value": 9.0}])])
  with pytest.raises(AgentExecutionError) as caught:
    with ifed.submit(plan, store, iterations=1) as task:
      task.wait()
      task.result()
  return caught.value


def test_original_raise_line_and_context_reset():
  import inspect
  lines, start = inspect.getsourcelines(spoofed_error_source)
  line = start + next(i for i, text in enumerate(lines) if 'raise RuntimeError' in text)
  error = _run_failure(spoofed_error_source)
  assert error.context['location'] == {
    'file': Path(__file__).resolve().relative_to(Path.cwd()).as_posix(),
    'function': 'spoofed_error_source', 'line': line,
  }
  assert 'PRIVATE_SENTINEL' not in str(error)
  following = _run_failure(mismatched_source)
  assert following.context['location'] is None
  assert following.reason == 'SOURCE_ROW_COUNT_MISMATCH'
  assert following.context['fields'] == [
    {'field': {'kind': 'SOURCE_OUTPUT', 'dataset': None, 'name': name}, 'expected': None,
     'actual': {'dtype': 'FLOAT32', 'shape': [rows]}}
    for name, rows in [('x', 2), ('y', 1)]
  ]


def test_data_derived_output_names_are_excluded():
  error = _run_failure(dynamic_key_source)
  assert error.reason == 'SOURCE_ROW_COUNT_MISMATCH'
  assert [item['field']['name'] for item in error.context['fields']] == ['x', 'y']
  assert 'secret_7' not in str(error)


def test_compiler_location_markers_are_idempotent_and_serializable():
  import io
  from ifed.compiler.diagnostics import prepare, _nodes
  class RaiseModule(torch.nn.Module):
    def forward(self, x: torch.Tensor) -> torch.Tensor:
      if x.numel() > 0:
        raise RuntimeError('PRIVATE_SENTINEL')
      return x
  scripted = torch.jit.script(RaiseModule())
  first = prepare(scripted)
  second = prepare(scripted)
  assert first == second
  assert sum(n.kind() == 'ifed::failure_location' for n in _nodes(scripted.forward.graph)) == 1
  buffer = io.BytesIO()
  torch.jit.save(scripted, buffer)
  buffer.seek(0)
  restored = torch.jit.load(buffer)
  with pytest.raises(torch.jit.Error):
    restored(torch.ones(1))


def test_public_context_rendering_and_invalid_metadata():
  from ifed._failures import safe_context, decode_context
  field = {'kind': 'SOURCE_OUTPUT', 'dataset': None, 'name': 'x'}
  observation = {'field': field, 'expected': None, 'actual': {'dtype': 'FLOAT32', 'shape': [123, 4]}}
  context = {'location': {'file': 'plan.py', 'function': 'source', 'line': 12}, 'fields': [observation]}
  error = AgentExecutionError('SOURCE_ROW_COUNT_MISMATCH', 'SOURCE_PREPARATION', context)
  assert 'plan.py:12' in str(error)
  assert 'float32[123, 4]' in str(error)
  report = {'reason': error.reason, 'stage': error.stage, 'count': 100, 'location': context['location'],
            'fields': [field], 'examples': [{'fields': [observation], 'count': 20}], 'otherCount': 80}
  counts = diagnostic_counts([report])
  assert len(counts) == 1 and counts[0][1] == 100
  assert 'Other variations: 80' in counts[0][0]
  assert 'Example (20 reports)' in counts[0][0]
  assert safe_context(dict(context, location={'file': '/private/plan.py', 'function': 'source', 'line': 1})) is None
  assert safe_context(dict(context, fields=[observation] * 9)) is None
  assert decode_context('{"fields":[{"field":[]}]}') is None


@pytest.mark.parametrize('exhausted', [True, False, None, 'true', 1])
def test_transfer_diagnostics_render_operation_reason_only(exhausted):
  reports = [dict(reason='ARTIFACT_STORAGE_UNAVAILABLE', stage='INPUT_STATE_DOWNLOAD', count=3,
                  retriesExhausted=exhausted, description='PRIVATE_URL', hint='Check PRIVATE_STORAGE'),
             dict(reason='ARTIFACT_ACCESS_DENIED', stage='RESULT_UPLOAD', count=1)]
  counts = diagnostic_counts(reports)
  snapshot = _Snapshot('task', 'Failed', diagnostics=counts)
  for output in (snapshot.text(), snapshot.html(1, True)):
    assert 'Input state download failed' in output
    assert 'Artifact storage was unavailable' in output
    assert 'Result upload failed' in output
    assert 'Artifact storage denied access' in output
    assert ('Retries exhausted' in output) == (exhausted is True)
    assert 'PRIVATE' not in output
    assert 'Check ' not in output
    assert 'Last confirmed stage' not in output


def test_retry_context_accepts_only_boolean_evidence():
  from ifed._failures import safe_context
  for exhausted in (True, False):
    assert safe_context({'fields': [], 'retriesExhausted': exhausted})['retriesExhausted'] is exhausted
  for invalid in ('true', 1, []):
    assert safe_context({'fields': [], 'retriesExhausted': invalid}) is None
