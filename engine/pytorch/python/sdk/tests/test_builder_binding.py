"""Network arguments read named source tensors without reshaping or casting."""

import re
from typing import Dict, Optional

import pytest
import torch

import ifed
from ifed.compiler import Compiler


class Tokens(ifed.Dataset):
  input_ids = ifed.Integer(3)
  label = ifed.Integer()


def token_source(data: Tokens) -> Dict[str, torch.Tensor]:
  return data.tensors()


class TokenSource(ifed.Source):
  def forward(self, data: Tokens) -> Dict[str, torch.Tensor]:
    return token_source(data)


class EmbeddingNet(torch.nn.Module):
  def __init__(self):
    super().__init__()
    self.emb = torch.nn.Embedding(8, 2)

  def forward(self, input_ids: torch.Tensor) -> torch.Tensor:
    return self.emb(input_ids).mean(dim=1)


class FeatureNet(torch.nn.Module):
  def forward(self, input_ids: torch.Tensor) -> torch.Tensor:
    return input_ids


def score(output: torch.Tensor, target: torch.Tensor) -> Dict[str, float]:
  return {"mean": float(output.mean())}


def build(flow, net, source, **kwargs):
  args = dict(net=net, source=source, target="label", **kwargs)
  if flow == "train":
    return ifed.build_train(**args, loss=ifed.Loss.cross_entropy)
  return ifed.build_evaluate(
    **args, evaluate=score, metrics=ifed.Metrics().register(avg=["mean"]),
  )


@pytest.mark.parametrize("flow", ["train", "evaluate"])
@pytest.mark.parametrize("source", [token_source, TokenSource()])
@pytest.mark.parametrize("traced", [False, True])
def test_single_embedding_input_preserves_shape_and_dtype(flow, source, traced):
  ids = torch.tensor([[1, 2, 3], [4, 5, 6]])
  net = EmbeddingNet()
  if traced:
    net = torch.jit.trace(net, (ids,))
  plan = build(flow, net, source)
  model = torch.jit.script(plan.model())
  actual = model({"input_ids": ids, "label": torch.tensor([0, 1])})
  torch.testing.assert_close(actual, net(ids))


@pytest.mark.parametrize("flow", ["train", "evaluate"])
def test_column_binding_cannot_read_the_target(flow):
  class Leaks(torch.nn.Module):
    def forward(self, label: torch.Tensor) -> torch.Tensor:
      return label

  with pytest.raises(ValueError, match="label it is asked to predict"):
    build(flow, Leaks(), token_source)


class TokenSeeds(ifed.Dataset):
  token = ifed.Integer()
  label = ifed.Integer()


def generated_tokens(data: TokenSeeds) -> Dict[str, torch.Tensor]:
  return {"input_ids": data.token.tensor().unsqueeze(1), "label": data.label.tensor()}


def test_single_computed_column_embedding_runs_through_native_evaluation():
  net = EmbeddingNet()
  with torch.no_grad():
    net.emb.weight.copy_(torch.arange(16).reshape(8, 2))
  ids = torch.tensor([[1], [4]])
  expected = float(net(ids).mean().detach())
  plan = build("evaluate", net, generated_tokens, batch_size=1)
  data = TokenSeeds.from_rows([
    {"token": 1, "label": 0},
    {"token": 4, "label": 1},
  ])
  with ifed.submit(plan, ifed.LocalDatastore(datasets=[data])) as task:
    task.wait()
    result = task.result()
  assert result.metrics.scalars["mean"] == pytest.approx(expected)


@pytest.mark.parametrize("helper", ["from_rows", "from_columns"])
def test_embedding_reads_integer_lists_in_local_loss_and_native_evaluation(helper):
  ids = [[1, 2, 3], [4, 5, 6]]
  labels = [0, 1]
  if helper == "from_rows":
    data = Tokens.from_rows([{"input_ids": row, "label": label}
                             for row, label in zip(ids, labels)])
  else:
    data = Tokens.from_columns(input_ids=ids, label=labels)
  net = EmbeddingNet()
  with torch.no_grad():
    net.emb.weight.copy_(torch.arange(16).reshape(8, 2))
  output = net(torch.tensor(ids))
  train = build("train", net, token_source)
  expected_loss = float(torch.nn.functional.cross_entropy(output, torch.tensor(labels)).detach())
  assert train.loss(train.init_state.params, data) == pytest.approx(expected_loss)
  evaluate = build("evaluate", net, token_source, batch_size=1)
  with ifed.submit(evaluate, ifed.LocalDatastore(datasets=[data])) as task:
    task.wait()
    result = task.result()
  assert result.metrics.scalars["mean"] == pytest.approx(float(output.mean().detach()))


def reordered_tokens(data: TokenSeeds) -> Dict[str, torch.Tensor]:
  return {"mask": torch.full((data.len(), 1), 2.0),
          "label": data.label.tensor(),
          "auxiliary": torch.full((data.len(), 1), 99.0),
          "input_ids": data.token.tensor().unsqueeze(1)}


class ReorderedSource(ifed.Source):
  def forward(self, data: TokenSeeds) -> Dict[str, torch.Tensor]:
    return reordered_tokens(data)


class TwoInputs(torch.nn.Module):
  def forward(self, input_ids: torch.Tensor, mask: torch.Tensor) -> torch.Tensor:
    return input_ids.float() - mask


class UnannotatedDefault(torch.nn.Module):
  def forward(self, input_ids, mask=None):
    return input_ids.float() if mask is None else input_ids.float() - mask


class TensorDefault(torch.nn.Module):
  def forward(self, input_ids: torch.Tensor, mask: torch.Tensor = None) -> torch.Tensor:
    return input_ids.float() if mask is None else input_ids.float() - mask


class StringTensorDefault(torch.nn.Module):
  def forward(self, input_ids: torch.Tensor, mask: "torch.Tensor" = None) -> torch.Tensor:
    return input_ids.float() if mask is None else input_ids.float() - mask


class OptionalDefault(torch.nn.Module):
  def forward(self, input_ids: torch.Tensor, mask: Optional[torch.Tensor] = None) -> torch.Tensor:
    return input_ids.float() if mask is None else input_ids.float() - mask


@pytest.mark.parametrize("flow", ["train", "evaluate"])
@pytest.mark.parametrize("source", [reordered_tokens, ReorderedSource()])
@pytest.mark.parametrize("net_type", [UnannotatedDefault, TensorDefault, StringTensorDefault])
def test_invalid_none_defaults_are_refused_before_compilation(flow, source, net_type):
  with pytest.raises(ValueError) as error:
    build(flow, net_type(), source)
  message = str(error.value)
  assert f"build_{flow}(net={net_type.__name__})" in message
  assert "TorchScript" in message
  assert "mask: Optional[torch.Tensor] = None" in message


@pytest.mark.parametrize("flow", ["train", "evaluate"])
@pytest.mark.parametrize("source", [reordered_tokens, ReorderedSource()])
def test_tensor_none_default_is_refused_with_python310_type_hints(flow, source, monkeypatch):
  import ifed.builder as builder

  original = builder.get_type_hints

  def python310_type_hints(fn, *args, **kwargs):
    hints = original(fn, *args, **kwargs)
    if fn is TensorDefault.forward:
      # Python 3.10 implicitly adds Optional for parameters defaulting to None.
      hints["mask"] = Optional[torch.Tensor]
    return hints

  monkeypatch.setattr(builder, "get_type_hints", python310_type_hints)
  with pytest.raises(ValueError, match=r"mask: Optional\[torch.Tensor\] = None"):
    build(flow, TensorDefault(), source)


@pytest.mark.parametrize("flow", ["train", "evaluate"])
def test_unresolved_forward_annotations_explain_the_builder_error(flow, monkeypatch):
  monkeypatch.setitem(TensorDefault.forward.__annotations__, "mask", "MissingTensor")
  with pytest.raises(ValueError, match=rf"build_{flow}\(net=\.\.\.\) could not resolve the type hints") as error:
    build(flow, TensorDefault(), reordered_tokens)
  assert isinstance(error.value.__cause__, NameError)


@pytest.mark.parametrize("flow", ["train", "evaluate"])
@pytest.mark.parametrize("source", [reordered_tokens, ReorderedSource()])
def test_optional_none_default_compiles_and_reads_the_named_source_tensor(flow, source, tmp_path):
  # Regression for #185: script() alone can accept an undefined Tensor default,
  # but saving it fails. Exercise the compiler's full artifact round trip.
  plan = build(flow, OptionalDefault(), source)
  result = Compiler(output_dir=str(tmp_path / "build")).compile(model=plan.model)
  model = torch.jit.load(result.model_pt)
  native = torch.classes.ifed.Dataset.create(
    {"token": torch.tensor([7, 11]), "label": torch.tensor([0, 1])}, {}, {}, [],
  )
  data = model.source_entry(native)
  torch.testing.assert_close(model(data), torch.tensor([[5.0], [9.0]]))


@pytest.mark.parametrize("flow", ["train", "evaluate"])
@pytest.mark.parametrize("source", [reordered_tokens, ReorderedSource()])
@pytest.mark.parametrize("compilation", ["python", "script", "trace"])
def test_argument_names_override_source_order_and_ignore_auxiliary_tensors(flow, source, compilation):
  net = TwoInputs()
  if compilation == "script":
    net = torch.jit.script(net)
  elif compilation == "trace":
    net = torch.jit.trace(net, (torch.ones(2, 1, dtype=torch.long), torch.ones(2, 1)))
  model = torch.jit.script(build(flow, net, source).model())
  data = {"mask": torch.tensor([[2.0], [3.0]]), "label": torch.tensor([0, 1]),
          "auxiliary": torch.ones(2, 1), "input_ids": torch.tensor([[7], [11]])}
  torch.testing.assert_close(model(data), torch.tensor([[5.0], [8.0]]))


@pytest.mark.parametrize("source", [reordered_tokens, ReorderedSource()])
def test_named_multi_input_binding_runs_through_native_batches(source):
  plan = build("evaluate", TwoInputs(), source, batch_size=1)
  data = TokenSeeds.from_rows([{"token": 7, "label": 0}, {"token": 11, "label": 1}])
  with ifed.submit(plan, ifed.LocalDatastore(datasets=[data])) as task:
    task.wait()
    result = task.result()
  assert result.metrics.scalars["mean"] == pytest.approx(7.0)


@pytest.mark.parametrize("flow", ["train", "evaluate"])
@pytest.mark.parametrize("keyword", ["features", "bind"])
def test_removed_binding_options_are_rejected(flow, keyword):
  with pytest.raises(TypeError, match="unexpected keyword argument"):
    build(flow, EmbeddingNet(), token_source, **{keyword: "unused"})


@pytest.mark.parametrize("source", [token_source, TokenSource()])
def test_a_named_tensor_is_not_flattened_or_cast(source):
  values = torch.ones(2, 3, 4, dtype=torch.int64)
  plan = build("evaluate", FeatureNet(), source)
  result = plan.model()({"input_ids": values})
  assert result is values


class RawText(ifed.Dataset):
  text = ifed.String()
  target = ifed.String()


def transformed_text(data: RawText) -> Dict[str, torch.Tensor]:
  return {"input_ids": torch.ones(data.len(), 3, dtype=torch.long),
          "target": torch.zeros(data.len(), dtype=torch.long)}


def test_custom_source_output_is_not_validated_as_raw_dataset_fields():
  plan = ifed.build_train(net=EmbeddingNet(), source=transformed_text,
                          target="target", loss=ifed.Loss.cross_entropy)
  model = torch.jit.script(plan.model())
  assert model({"input_ids": torch.ones(2, 3, dtype=torch.long)}).shape == (2, 2)


class Ready(ifed.Dataset):
  target = ifed.Float()
  input = ifed.Float(2)


def ready(data: Ready) -> Dict[str, torch.Tensor]:
  return data.tensors()


class ReadySource(ifed.Source):
  def forward(self, data: Ready) -> Dict[str, torch.Tensor]:
    return data.tensors()


@pytest.mark.parametrize("flow", ["train", "evaluate"])
@pytest.mark.parametrize("source", [Ready, ready, ReadySource()])
def test_target_is_the_default_label_for_every_source(flow, source):
  net = torch.nn.Linear(2, 1)
  if flow == "train":
    plan = ifed.build_train(net=net, source=source, loss=ifed.Loss.mse)
  else:
    plan = ifed.build_evaluate(net=net, source=source, evaluate=score,
                               metrics=ifed.Metrics().register(avg=["mean"]))
  model = torch.jit.script(plan.model())
  assert model.target == "target"
  inputs = torch.ones(3, 2)
  torch.testing.assert_close(model({"input": inputs, "target": torch.zeros(3)}), net(inputs))


@pytest.mark.parametrize("flow", ["train", "evaluate"])
def test_dataset_without_target_needs_an_explicit_target(flow):
  args = dict(net=EmbeddingNet(), source=Tokens)
  with pytest.raises(ValueError, match="target='target'.*not a field"):
    if flow == "train":
      ifed.build_train(**args, loss=ifed.Loss.cross_entropy)
    else:
      ifed.build_evaluate(**args, evaluate=score,
                           metrics=ifed.Metrics().register(avg=["mean"]))


@pytest.mark.parametrize("flow", ["train", "evaluate"])
@pytest.mark.parametrize("target, error", [(None, TypeError), (42, TypeError), ("", ValueError)])
def test_target_is_a_nonempty_tensor_name(flow, target, error):
  args = dict(net=torch.nn.Linear(2, 1), source=Ready, target=target)
  with pytest.raises(error, match="tensor name"):
    if flow == "train":
      ifed.build_train(**args, loss=ifed.Loss.mse)
    else:
      ifed.build_evaluate(**args, evaluate=score,
                           metrics=ifed.Metrics().register(avg=["mean"]))


def missing_input(data: Tokens) -> Dict[str, torch.Tensor]:
  return {"features": data.input_ids.tensor(), "label": data.label.tensor()}


def missing_target(data: Tokens) -> Dict[str, torch.Tensor]:
  return {"input_ids": data.input_ids.tensor(), "labels": data.label.tensor()}


class MissingFieldSource(ifed.Source):
  def __init__(self, field: str):
    super().__init__()
    self.field = field
    self.calls = 0

  def forward(self, data: Tokens) -> Dict[str, torch.Tensor]:
    self.calls += 1
    if self.field == "input_ids":
      return missing_input(data)
    return missing_target(data)


MISSING_FIELDS = [
  (missing_input, "input_ids", "required by EmbeddingNet.forward()", "features", "label"),
  (missing_target, "label", "configured as target", "input_ids", "labels"),
]


@pytest.mark.parametrize("source, field, reason, first, second", MISSING_FIELDS)
@pytest.mark.parametrize("stateful", [False, True])
@pytest.mark.parametrize("flow", ["train", "evaluate"])
@pytest.mark.parametrize("compiled", [False, True])
def test_missing_source_fields_are_checked_before_forward(
  source, field, reason, first, second, stateful, flow, compiled, tmp_path,
):
  plan = build(flow, EmbeddingNet(), MissingFieldSource(field) if stateful else source)
  model = plan.model()
  if compiled:
    result = Compiler(output_dir=str(tmp_path / "build")).compile(model=plan.model)
    model = torch.jit.load(result.model_pt)
  native = torch.classes.ifed.Dataset.create(
    {"input_ids": torch.tensor([[1, 2, 3]]), "label": torch.tensor([0])}, {}, {}, [],
  )
  message = f"source() is missing '{field}', {reason}. Available fields: "
  with pytest.raises((ValueError, torch.jit.Error), match=re.escape(message)) as error:
    if compiled:
      model.source_entry(native)
    else:
      model.source(Tokens(native))
  assert first in str(error.value) and second in str(error.value)
  if stateful:
    assert model.src.calls == 1


@pytest.mark.parametrize("source, field, reason, first, second", MISSING_FIELDS)
@pytest.mark.parametrize("stateful", [False, True])
def test_local_loss_reports_missing_fields_before_running_network(
  source, field, reason, first, second, stateful,
):
  plan = build("train", EmbeddingNet(), MissingFieldSource(field) if stateful else source)
  data = Tokens.from_columns(input_ids=[[99, 99, 99]], label=[0])
  with pytest.raises(ValueError, match=re.escape(f"source() is missing '{field}', {reason}")):
    plan.loss(plan.init_state.params, data)


@pytest.mark.parametrize("source, field, reason, first, second", MISSING_FIELDS)
@pytest.mark.parametrize("flow", ["train", "evaluate"])
def test_native_execution_reports_missing_source_fields(source, field, reason, first, second, flow):
  plan = build(flow, EmbeddingNet(), source)
  data = Tokens.from_columns(input_ids=[[99, 99, 99]], label=[0])
  with pytest.raises(ifed.AgentExecutionError, match="Last confirmed stage: Source preparation"):
    with ifed.submit(plan, ifed.LocalDatastore(datasets=[data])) as task:
      task.wait()
      task.result()


@pytest.mark.parametrize("flow", ["train", "evaluate"])
@pytest.mark.parametrize("rows", [0, 2])
def test_source_validation_accepts_computed_and_extra_fields_and_empty_batches(flow, rows, tmp_path):
  plan = build(flow, TwoInputs(), reordered_tokens)
  result = Compiler(output_dir=str(tmp_path / "build")).compile(model=plan.model)
  model = torch.jit.load(result.model_pt)
  native = torch.classes.ifed.Dataset.create(
    {"token": torch.ones(rows, dtype=torch.int64), "label": torch.zeros(rows, dtype=torch.int64)},
    {}, {}, [],
  )
  out = model.source_entry(native)
  assert set(out) == {"input_ids", "mask", "label", "auxiliary"}
  assert out["input_ids"].shape == (rows, 1)
