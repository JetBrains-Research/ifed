import pytest
import torch

from ifed import Integer
from ifed._progress import _Snapshot, _terminal_view
from ifed._warnings import warning_counts
from ifed.player import _in_memory_tensors, _meta_from_schema, _parquet_tensors


def test_warning_message_explains_reason_and_avoidance_without_values():
  warning = {"reason": "MPS_PRECISION_REDUCED", "stage": "TRAINING",
             "field": {"kind": "SOURCE_OUTPUT", "dataset": None, "name": "features"}}
  counts = warning_counts([{"warning": warning, "count": 2}, {"warning": warning, "count": 1}])
  [(message, count)] = counts.items()
  assert count == 3
  assert 'source["features"]' in message
  assert "float64" in message and "float32" in message
  assert "CPU" in message and "CUDA" in message


def test_errors_and_warnings_have_distinct_color_and_plain_labels():
  snapshot = _Snapshot("Task", "Completed", errors=(("ENGINE_CRASH", 2),), warnings=(("precision reduced", 3),))
  rows = list(_terminal_view(snapshot, 1, True).renderable.renderables)
  assert [(row.plain, row.style) for row in rows[-2:]] == [
    ("Error: ENGINE_CRASH: 2", "red"), ("Warning: precision reduced: 3", "yellow")]
  assert [(span.start, span.end, span.style) for row in rows[-2:] for span in row.spans] == [
    (0, 5, "bold"), (0, 7, "bold")]
  assert "Error: ENGINE_CRASH: 2" in snapshot.text()
  assert "Warning: precision reduced: 3" in snapshot.text()
  html = snapshot.html(1, True)
  assert 'class="ifed-progress-errors"' in html and '<summary><strong>Errors</strong> (2)</summary>' in html
  assert 'class="ifed-progress-warnings"' in html and '<summary><strong>Warnings</strong> (3)</summary>' in html


@pytest.mark.parametrize("bits", [16, 32, 64])
def test_unsupported_unsigned_tensor_declaration_fails_immediately(bits):
  with pytest.raises(ValueError, match="unsigned 8-bit"):
    Integer(bits=bits, signed=False)


@pytest.mark.parametrize("column", [False, True])
def test_unsigned_byte_rows_and_columns_are_exact(column):
  field = Integer(bits=8, signed=False)
  field.name = "pixel"
  meta = _meta_from_schema(type("Pixels", (), {"schema": [field]}))
  source = {"pixel": [0, 255]} if column else [{"pixel": 0}, {"pixel": 255}]
  tensors, _, _ = _in_memory_tensors("Pixels", source, meta)
  assert tensors["pixel"].dtype == torch.uint8
  assert tensors["pixel"].tolist() == [0, 255]


@pytest.mark.parametrize("arrow_type,dtype,maximum", [
  ("uint8", torch.uint8, 255), ("uint16", torch.int32, 65535), ("uint32", torch.int64, 4294967295),
])
def test_parquet_unsigned_values_widen_exactly(arrow_type, dtype, maximum):
  import pyarrow as pa
  table = pa.table({"value": pa.array([0, maximum, None], type=pa.type_for_alias(arrow_type))})
  tensors, _, nulls = _parquet_tensors("Values", table, {"value": dtype})
  assert tensors["value"].dtype == dtype
  assert tensors["value"].tolist() == [0, maximum, 0]
  assert nulls == ["value"]
  assert tensors["value.__null__"].tolist() == [False, False, True]


def test_parquet_unsigned_long_is_rejected_without_wrapping():
  import pyarrow as pa
  table = pa.table({"value": pa.array([2**64 - 1], type=pa.uint64())})
  with pytest.raises(TypeError, match="uint64 is unsupported"):
    _parquet_tensors("Values", table, {})
