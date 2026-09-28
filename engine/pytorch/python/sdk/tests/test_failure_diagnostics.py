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
  reasons = re.findall(r'  ([A-Z_]+)\("([^"]+)", "([^"]+)"\)', source)
  stages = re.findall(r'  ([A-Z_]+)\("([^"]+)"\)', source)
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
