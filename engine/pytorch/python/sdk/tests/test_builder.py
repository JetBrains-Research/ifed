"""build_train: assembly, dataset resolution, validation errors, and the strategies alone."""

import inspect
import os
import re
import sys
import tempfile
import warnings
from typing import Dict, Final, List

import numpy
import pytest
import torch
import torch.nn as nn
import torch.nn.functional as F

import ifed
from ifed import (
  AggrState, AgentState, Dataset, EvalContext, EvalStage, Evaluate, FedAvg, FedSgd, Float,
  Flow, Integer, InterState, Loss, Metrics, MetricsBundle, MulticlassMetrics, Optimizer,
  MetricAgg, Scores, ServerState, Strategy, String, aggregate_metrics, build_train,
)
from ifed.config import _federated_configs

# tests/ -> sdk/ -> python/ -> pytorch/ -> engine/ -> repo root
_TOK_JSON = os.path.normpath(os.path.join(
  os.path.dirname(os.path.abspath(__file__)),
  "../../../../../examples/pytorch-text-classification/tokenizer.json",
))


class Iris(Dataset):
  sepal_length = Float(); sepal_width = Float()
  petal_length = Float(); petal_width = Float(); species = Integer()


class MyNet(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc1 = nn.Linear(4, 16)
    self.fc2 = nn.Linear(16, 3)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.fc2(torch.relu(self.fc1(x)))


def source(data: Iris) -> Dict[str, torch.Tensor]:
  return data.tensors()


def accuracy(output: torch.Tensor, target: torch.Tensor) -> Dict[str, float]:
  hits = float((output.argmax(dim=1) == target.long()).sum().item())
  out: Dict[str, float] = {"acc": hits / float(target.size(0))}
  return out


def _floor(**kwargs):
  kwargs.setdefault("loss", Loss.cross_entropy)
  if "evaluate" in kwargs:
    kwargs.setdefault("metrics", Metrics().register(avg=["acc"]))
  return build_train(net=MyNet(), source=source, target="species", **kwargs)


def _with_net(net, **kwargs):
  kwargs.setdefault("loss", Loss.cross_entropy)
  kwargs.setdefault("source", source)
  return build_train(net=net, target="species", **kwargs)


# --- Assembly ---

def test_model_class_is_bound_as_an_attribute_of_its_own_module():
  model = _floor().model
  module = sys.modules[model.__module__]
  assert getattr(module, model.__name__) is model


def test_the_model_class_and_the_plan_are_named_after_the_net():
  plan = _floor()
  assert plan.model.__name__ == "MyNet"
  assert plan.name == "MyNet"


def test_final_annotations_are_present_on_the_model_class():
  annotations = _floor().model.__annotations__
  assert annotations["features"] == Final[List[str]]
  assert annotations["target"] == Final[str]
  assert annotations["prefix"] == Final[str]
  assert annotations["trains"] == Final[bool]


def test_the_trains_flag_is_on_for_a_training_round():
  assert _floor().model().trains is True


def test_the_accumulator_buffers_are_registered():
  instance = _floor().model()
  buffers = dict(instance.named_buffers())
  assert set(buffers) == {"rows", "loss_sum", "seen"}
  assert buffers["rows"].shape == (1,)
  assert buffers["loss_sum"].shape == (1,)
  assert buffers["seen"].shape == (1,)


def test_the_metrics_accumulator_is_the_one_that_was_passed():
  accumulator = MulticlassMetrics(3)
  instance = _floor(metrics=accumulator).model()
  assert instance.metrics is accumulator


def test_the_metrics_accumulator_defaults_to_a_plain_metrics():
  instance = _floor().model()
  assert type(instance.metrics) is Metrics


def test_federate_config_registered_with_the_floor_defaults():
  instance = _floor().model()
  cfg = _federated_configs[type(instance)]
  assert isinstance(cfg.flow, Flow.Train)
  assert isinstance(cfg.flow.optimizer, Optimizer.Sgd)
  assert cfg.flow.local_epochs == 1
  assert cfg.flow.shuffle is True
  assert cfg.flow.evaluate is None
  assert cfg.batch_size == 32


def test_federate_config_reads_the_optimizer_and_epochs_off_the_strategy():
  optimizer = Optimizer.Adam(lr=0.01)
  plan = _floor(
    strategy=FedAvg(optimizer=optimizer, local_epochs=3), shuffle=False, batch_size=16,
  )
  cfg = _federated_configs[type(plan.model())]
  assert cfg.flow.optimizer is optimizer
  assert cfg.flow.local_epochs == 3
  assert cfg.flow.shuffle is False
  assert cfg.batch_size == 16


def test_evaluate_lowers_to_the_flows_own_train_evaluate():
  plan = _floor(evaluate=Evaluate(accuracy, holdout=0.25, at=EvalStage.AFTER_EPOCH))
  cfg = _federated_configs[type(plan.model())]
  assert cfg.flow.evaluate.dataset_frac == 0.25
  assert int(cfg.flow.evaluate.stage) == int(EvalStage.AFTER_EPOCH)


def test_two_builds_do_not_overwrite_each_others_class():
  plan_a = _floor()
  plan_b = _floor()
  assert plan_a.model is not plan_b.model
  module_a = sys.modules[plan_a.model.__module__]
  module_b = sys.modules[plan_b.model.__module__]
  assert module_a is not module_b
  assert getattr(module_a, plan_a.model.__name__) is plan_a.model
  assert getattr(module_b, plan_b.model.__name__) is plan_b.model


# --- Dataset resolution ---

def test_default_features_are_derived_from_the_schema_minus_target():
  instance = _floor().model()
  assert instance.features == ["sepal_length", "sepal_width", "petal_length", "petal_width"]


def test_default_features_exclude_string_fields():
  class Notes(Dataset):
    text = String(); score = Float(); label = Integer()

  def notes_source(data: Notes) -> Dict[str, torch.Tensor]:
    return data.tensors()

  plan = build_train(
    net=MyNet(), source=notes_source, loss=Loss.cross_entropy, target="label",
  )
  assert plan.model().features == ["score"]


def test_explicit_features_are_honoured_in_order():
  instance = _floor(features=["petal_width", "sepal_length"]).model()
  assert instance.features == ["petal_width", "sepal_length"]


def test_a_dataset_class_as_source_defaults_the_target_to_its_last_numeric_field():
  instance = build_train(net=MyNet(), source=Iris, loss=Loss.cross_entropy).model()
  assert instance.target == "species"
  assert instance.features == ["sepal_length", "sepal_width", "petal_length", "petal_width"]


def test_a_dataset_class_as_source_installs_a_method_named_source():
  model = build_train(net=MyNet(), source=Iris, loss=Loss.cross_entropy).model
  assert model.source.__name__ == "source"
  annotated = [v for k, v in model.source.__annotations__.items() if k != "return"]
  assert annotated == [Iris]


def test_source_annotating_two_datasets_derives_features_from_their_union():
  class Extra(Dataset):
    weight = Float(); flag = Integer()

  def joined(iris: Iris, extra: Extra) -> Dict[str, torch.Tensor]:
    out = iris.tensors()
    out.update(extra.tensors())
    return out

  instance = build_train(
    net=MyNet(), source=joined, loss=Loss.cross_entropy, target="species",
  ).model()
  assert instance.features == [
    "sepal_length", "sepal_width", "petal_length", "petal_width", "weight", "flag",
  ]


@pytest.mark.parametrize("bad", [42, "Iris", object()])
def test_source_takes_a_function_or_a_dataset_class_and_nothing_else(bad):
  with pytest.raises(TypeError, match="source="):
    build_train(net=MyNet(), source=bad, loss=Loss.cross_entropy, target="species")


def test_source_without_a_dataset_annotation_raises():
  def bare(data) -> Dict[str, torch.Tensor]:
    return {}

  with pytest.raises(ValueError, match="annotates none"):
    build_train(net=MyNet(), source=bare, loss=Loss.cross_entropy, target="species")


def test_a_zero_parameter_function_source_is_refused_for_taking_too_few_parameters():
  def empty_source() -> Dict[str, torch.Tensor]:
    return {}

  with pytest.raises(ValueError, match=r"def source\(data: MyDataset\) -> Rows.*one or more parameters.* takes 0"):
    build_train(net=MyNet(), source=empty_source, loss=Loss.cross_entropy, target="species")


def test_a_zero_parameter_object_source_is_refused_for_taking_too_few_parameters():
  class EmptySource(ifed.Source):
    def forward(self) -> Dict[str, torch.Tensor]:
      return {}

  with pytest.raises(ValueError, match=r"def forward\(self, data: MyDataset\) -> Rows.*one or more parameters.* takes 0"):
    build_train(net=MyNet(), source=EmptySource(), loss=Loss.cross_entropy, target="species")


def test_source_taking_self_raises():
  def method(self, data: Iris) -> Dict[str, torch.Tensor]:
    return data.tensors()

  with pytest.raises(ValueError, match="takes no self"):
    build_train(net=MyNet(), source=method, loss=Loss.cross_entropy, target="species")


def test_a_function_source_reads_four_datasets_in_annotation_order():
  class A(Dataset):
    a = Float()

  class B(Dataset):
    b = Float()

  class C(Dataset):
    c = Float()

  class D(Dataset):
    d = Float()

  def four(a: A, b: B, c: C, d: D) -> Dict[str, torch.Tensor]:
    return a.tensors()

  plan = build_train(net=MyNet(), source=four, loss=Loss.cross_entropy, target="a")
  assert _body(plan, "source") == "return _IFED_PERMUTE(_IFED_USER_SOURCE(d0, d1, d2, d3))"
  assert type(plan.model())._ifed_local.datasets == (A, B, C, D)


def test_source_with_a_non_dataset_parameter_raises():
  def mixed(data: Iris, extra: int) -> Dict[str, torch.Tensor]:
    return data.tensors()

  with pytest.raises(ValueError, match="annotate no Dataset"):
    build_train(net=MyNet(), source=mixed, loss=Loss.cross_entropy, target="species")


def test_source_annotating_the_same_dataset_twice_raises():
  def twice(a: Iris, b: Iris) -> Dict[str, torch.Tensor]:
    return a.tensors()

  with pytest.raises(ValueError, match="twice"):
    build_train(net=MyNet(), source=twice, loss=Loss.cross_entropy, target="species")


# --- target= and features= ---

def test_a_written_source_needs_the_target_named():
  with pytest.raises(ValueError, match="only defaults when source= is a Dataset class"):
    build_train(net=MyNet(), source=source, loss=Loss.cross_entropy)


def test_a_dataset_class_as_source_refuses_a_target_it_does_not_declare():
  with pytest.raises(ValueError, match="not a field of Iris"):
    build_train(net=MyNet(), source=Iris, loss=Loss.cross_entropy, target="nope")


def test_a_written_source_may_name_a_target_it_computes():
  def computed(data: Iris) -> Dict[str, torch.Tensor]:
    out = data.tensors()
    out["is_virginica"] = (out["species"] == 2).float()
    return out

  instance = build_train(
    net=MyNet(), source=computed, loss=Loss.bce, target="is_virginica",
  ).model()
  assert instance.target == "is_virginica"


def test_a_string_target_raises_instead_of_a_missing_key_on_the_agent():
  class Notes(Dataset):
    text = String(); score = Float()

  def notes_source(data: Notes) -> Dict[str, torch.Tensor]:
    return data.tensors()

  with pytest.raises(ValueError, match="string field"):
    build_train(net=MyNet(), source=notes_source, loss=Loss.mse, target="text")


def test_a_dataset_class_as_source_refuses_a_feature_it_does_not_declare():
  with pytest.raises(ValueError, match="does not\ndeclare|does not declare"):
    build_train(
      net=MyNet(), source=Iris, loss=Loss.cross_entropy, features=["nope", "sepal_width"],
    )


def test_a_written_source_may_name_a_feature_it_computes():
  def computed(data: Iris) -> Dict[str, torch.Tensor]:
    out = data.tensors()
    out["big"] = out["petal_length"] * 2.0
    return out

  instance = build_train(
    net=MyNet(), source=computed, loss=Loss.cross_entropy, target="species",
    features=["big", "sepal_width"],
  ).model()
  assert instance.features == ["big", "sepal_width"]


def test_a_string_field_named_as_a_feature_raises_instead_of_a_missing_key():
  class Notes(Dataset):
    text = String(); score = Float(); label = Integer()

  def notes_source(data: Notes) -> Dict[str, torch.Tensor]:
    return data.tensors()

  with pytest.raises(ValueError, match="string field"):
    build_train(
      net=MyNet(), source=notes_source, loss=Loss.cross_entropy, target="label",
      features=["text"],
    )


def test_duplicate_feature_names_raise():
  with pytest.raises(ValueError, match="more than once"):
    _floor(features=["sepal_width", "sepal_width"])


def test_features_as_a_bare_string_raises_instead_of_being_read_per_character():
  with pytest.raises(TypeError, match="takes a list of field names"):
    _floor(features="sepal_width")


def test_target_named_inside_explicit_features_raises():
  with pytest.raises(ValueError, match="names target"):
    _floor(features=["sepal_width", "species"])


def test_empty_derived_feature_list_raises():
  class OneField(Dataset):
    only = Integer()

  def one(data: OneField) -> Dict[str, torch.Tensor]:
    return data.tensors()

  with pytest.raises(ValueError, match="empty feature list"):
    build_train(net=MyNet(), source=one, loss=Loss.cross_entropy, target="only")


def test_a_dataset_class_source_whose_only_field_is_the_target_raises_pass_features():
  class OnlyLabel(Dataset):
    label = Integer()

  with pytest.raises(ValueError, match="Pass features= naming numeric fields"):
    build_train(net=MyNet(), source=OnlyLabel, loss=Loss.cross_entropy, target="label")


# --- what forward is handed ---

class RowsNet(nn.Module):
  """FederatedModel's own signature, which no library ships and build_train does not fill."""

  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(2, 3)

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return self.fc(torch.stack([data["petal_length"], data["petal_width"]], dim=1))


def test_a_tensor_net_cats_the_feature_columns():
  from ifed.builder.hooks import _template_forward

  assert _floor().model.forward.__code__ is _template_forward.__code__


def test_one_parameter_naming_no_column_is_still_the_cat():
  class Plain(nn.Module):
    def forward(self, x: torch.Tensor) -> torch.Tensor:
      return x

  assert _with_net(Plain(), source=Iris).model().features == [
    "sepal_length", "sepal_width", "petal_length", "petal_width",
  ]


def test_a_lone_parameter_that_names_a_source_field_is_refused_as_ambiguous():
  # the keys a written source() returns are unknowable, so a lone name cannot be trusted
  def rename(data: Iris) -> Dict[str, torch.Tensor]:
    out = data.tensors()
    return {"sepal_length": out["sepal_length"], "species": out["species"]}

  class Named(nn.Module):
    def forward(self, sepal_length: torch.Tensor) -> torch.Tensor:
      return sepal_length

  with pytest.raises(ValueError, match=r"one parameter 'sepal_length' names a field of Iris"):
    build_train(net=Named(), source=rename, target="species", loss=Loss.cross_entropy)


def test_a_dict_annotated_net_is_refused():
  with pytest.raises(ValueError, match="FederatedModel's own contract"):
    _with_net(RowsNet())


def test_a_traced_dict_annotated_net_is_refused_too():
  traced = torch.jit.trace(RowsNet(), ({"petal_length": torch.ones(4), "petal_width": torch.ones(4)},), strict=False)
  with pytest.raises(ValueError, match="FederatedModel's own contract"):
    _with_net(traced)


# --- a net that names its columns ---

class TwoColumnNet(nn.Module):
  """The ordinary shape: positional parameters, no dict, no wrapper."""

  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(2, 3)

  def forward(self, petal_length: torch.Tensor, petal_width: torch.Tensor) -> torch.Tensor:
    left = petal_length.reshape([petal_length.size(0), 1]).float()
    right = petal_width.reshape([petal_width.size(0), 1]).float()
    return self.fc(torch.cat([left, right], dim=1))


def _body(plan, attr):
  """The last line of a generated method: its text is the whole binding decision."""
  return inspect.getsource(getattr(type(plan.model()), attr)).strip().splitlines()[-1].strip()


def _args(plan, count):
  columns = re.findall(r"data\['([^']+)'\]", _body(plan, "forward"))
  assert len(columns) == count
  return columns


def test_a_multi_parameter_net_reads_the_columns_its_parameters_name():
  plan = _with_net(TwoColumnNet(), source=Iris)
  assert _args(plan, 2) == ["petal_length", "petal_width"]


def test_a_single_parameter_net_still_gets_the_cat_d_tensor():
  from ifed.builder.hooks import _template_forward

  # unchanged: one parameter is the old contract, whatever it is called
  plan = _with_net(MyNet())
  assert plan.model().features == ["sepal_length", "sepal_width", "petal_length", "petal_width"]
  assert plan.model.forward.__code__ is _template_forward.__code__


def test_a_lone_parameter_over_a_dataset_class_source_binds_by_name_not_the_cat():
  class OneColumnNet(nn.Module):
    def forward(self, petal_length: torch.Tensor) -> torch.Tensor:
      return petal_length

  plan = _with_net(OneColumnNet(), source=Iris)
  assert _body(plan, "forward") == "return self.net(data['petal_length'])"
  assert _args(plan, 1) == ["petal_length"]


def test_a_name_bound_net_refuses_features():
  with pytest.raises(ValueError, match="Nothing would read features="):
    _with_net(TwoColumnNet(), features=["petal_length"])


def test_a_parameter_naming_no_column_raises():
  class Wrong(nn.Module):
    def forward(self, petal_length: torch.Tensor, nope: torch.Tensor) -> torch.Tensor:
      return petal_length

  with pytest.raises(ValueError, match="'nope' matches none of"):
    _with_net(Wrong(), source=Iris)


def test_a_parameter_the_old_field_param_suffix_rule_would_have_matched_now_raises():
  class NearMiss(nn.Module):
    def forward(self, length: torch.Tensor, petal_length: torch.Tensor) -> torch.Tensor:
      return petal_length

  with pytest.raises(
    ValueError,
    match=r"takes 'length', which matches no column, before \['petal_length'\], which do",
  ):
    _with_net(NearMiss(), source=Iris)


def test_a_parameter_reading_the_target_raises():
  class Leaks(nn.Module):
    def forward(self, petal_width: torch.Tensor, species: torch.Tensor) -> torch.Tensor:
      return petal_width

  with pytest.raises(ValueError, match="the label it is asked to predict"):
    _with_net(Leaks())


def test_trailing_parameters_with_defaults_are_left_at_their_defaults():
  class Optional3(nn.Module):
    def __init__(self):
      super().__init__()
      self.fc = nn.Linear(2, 3)

    def forward(self, petal_length: torch.Tensor, petal_width: torch.Tensor,
                token_type_ids: torch.Tensor = None) -> torch.Tensor:
      left = petal_length.reshape([petal_length.size(0), 1]).float()
      right = petal_width.reshape([petal_width.size(0), 1]).float()
      return self.fc(torch.cat([left, right], dim=1))

  assert _args(_with_net(Optional3(), source=Iris), 2) == ["petal_length", "petal_width"]


def test_a_missing_parameter_before_a_named_one_is_not_skipped():
  class Gap(nn.Module):
    def forward(self, nope: torch.Tensor = None,
                petal_width: torch.Tensor = None) -> torch.Tensor:
      return petal_width

  with pytest.raises(ValueError, match="cannot skip one"):
    _with_net(Gap(), source=Iris)


def test_a_nine_parameter_net_binds_every_column_by_name():
  class Nine(nn.Module):
    def forward(self, a, b, c, d, e, f, g, h, i) -> torch.Tensor:
      return a

  def nine(data: Iris) -> Dict[str, torch.Tensor]:
    out = {name: data.sepal_length.tensor() for name in "abcdefghi"}
    out["species"] = data.species.tensor()
    return out

  plan = build_train(net=Nine(), source=nine, target="species", loss=Loss.cross_entropy)
  assert _args(plan, 9) == list("abcdefghi")


def test_a_source_of_your_own_has_its_column_names_taken_on_trust():
  # the keys a written source() returns are not knowable here, so the names are not checked
  def rename(data: Iris) -> Dict[str, torch.Tensor]:
    out = data.tensors()
    return {"whatever": out["petal_length"], "other": out["petal_width"],
            "species": out["species"]}

  plan = build_train(net=TwoColumnNet(), source=rename, target="species",
                     loss=Loss.cross_entropy)
  assert _args(plan, 2) == ["petal_length", "petal_width"]


# --- source= an object ---

class Reviews(Dataset):
  text = String()
  label = Integer()


class TextNet(nn.Module):
  """The HF parameter names, so nothing about it mentions IFED."""

  def __init__(self, vocab: int, pad: int = 0):
    super().__init__()
    self.emb = nn.Embedding(vocab, 8, padding_idx=pad)
    self.fc = nn.Linear(8, 2)

  def forward(self, input_ids: torch.Tensor, attention_mask: torch.Tensor) -> torch.Tensor:
    mask = attention_mask.unsqueeze(-1).float()
    emb = self.emb(input_ids) * mask
    return self.fc(emb.sum(dim=1) / mask.sum(dim=1).clamp_min(1.0))


class ObjSource(ifed.Source):
  """State in __init__, columns out of forward(): the object shape's whole point."""

  def forward(self, data: Iris) -> Dict[str, torch.Tensor]:
    return data.tensors()


class LinearNet(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(4, 3)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.fc(x)


class FrozenParamSource(ifed.Source):
  """Source-only state that must never travel as net= does: a frozen weight, a buffer."""

  def __init__(self):
    super().__init__()
    self.w = nn.Parameter(torch.ones(1), requires_grad=False)
    self.register_buffer("scale", torch.ones(1))

  def forward(self, data: Iris) -> Dict[str, torch.Tensor]:
    return data.tensors()


def test_a_dataset_class_source_builds_and_scripts():
  plan = build_train(net=MyNet(), source=Iris, target="species", loss=Loss.cross_entropy)
  torch.jit.script(plan.model())


def test_a_function_source_builds_and_scripts():
  torch.jit.script(_floor().model())


def test_an_object_source_builds_and_scripts():
  plan = build_train(net=MyNet(), source=ObjSource(), target="species", loss=Loss.cross_entropy)
  torch.jit.script(plan.model())


def test_a_source_objects_tokenizer_round_trips_through_the_scripted_model():
  tok = ifed.Tokenizer.from_file(_TOK_JSON, max_len=8)

  class TextSource(ifed.Source):
    def __init__(self, tok):
      super().__init__()
      self.tok = tok

    def forward(self, data: Reviews) -> Dict[str, torch.Tensor]:
      input_ids, attention_mask = data.text.tokenize(self.tok)
      return {
        "input_ids": input_ids, "attention_mask": attention_mask, "label": data.label.tensor(),
      }

  plan = build_train(
    net=TextNet(tok.vocab_size(), tok.pad_id()), source=TextSource(tok), target="label",
    loss=Loss.cross_entropy,
  )
  scripted = torch.jit.script(plan.model())
  tmp = tempfile.mktemp(suffix=".pt")
  try:
    torch.jit.save(scripted, tmp)
    reloaded = torch.jit.load(tmp)
    assert reloaded.src.tok.vocab_size() == tok.vocab_size()
  finally:
    if os.path.exists(tmp):
      os.remove(tmp)


def test_a_source_that_is_also_the_net_is_refused():
  net = ObjSource()
  with pytest.raises(ValueError, match="different jobs"):
    build_train(net=net, source=net, target="species", loss=Loss.cross_entropy)


def test_a_source_module_that_does_not_subclass_source_is_refused():
  class PlainSource(nn.Module):
    def forward(self, data: Iris) -> Dict[str, torch.Tensor]:
      return data.tensors()

  with pytest.raises(TypeError, match=r"subclasses ifed\.Source.*class PlainSource\(ifed\.Source\)"):
    build_train(net=MyNet(), source=PlainSource(), target="species", loss=Loss.cross_entropy)


def test_a_source_with_no_forward_at_all_is_refused_by_name():
  class NoForward(ifed.Source):
    pass

  with pytest.raises(ValueError, match="NoForward subclasses ifed.Source and defines no forward"):
    build_train(net=MyNet(), source=NoForward(), target="species", loss=Loss.cross_entropy)


def test_a_source_that_names_its_method_source_instead_of_forward_is_refused_by_name():
  class NamedSource(ifed.Source):
    def source(self, data: Iris) -> Dict[str, torch.Tensor]:
      return data.tensors()

  with pytest.raises(ValueError, match="the name on the class is forward, not source"):
    build_train(net=MyNet(), source=NamedSource(), target="species", loss=Loss.cross_entropy)


def test_a_scripted_source_is_refused():
  with pytest.raises(TypeError, match="scripted or traced"):
    build_train(
      net=MyNet(), source=torch.jit.script(ObjSource()), target="species",
      loss=Loss.cross_entropy,
    )


def test_a_traced_source_is_refused_too():
  class TinySource(nn.Module):
    def forward(self, x: torch.Tensor) -> torch.Tensor:
      return x

  traced = torch.jit.trace(TinySource(), (torch.ones(4),))
  with pytest.raises(TypeError, match="scripted or traced"):
    build_train(net=MyNet(), source=traced, target="species", loss=Loss.cross_entropy)


def test_a_source_with_a_trainable_parameter_is_refused():
  class Trainable(ifed.Source):
    def __init__(self):
      super().__init__()
      self.w = nn.Parameter(torch.ones(1))

    def forward(self, data: Iris) -> Dict[str, torch.Tensor]:
      return data.tensors()

  with pytest.raises(ValueError, match="trainable parameter 'w'"):
    build_train(net=MyNet(), source=Trainable(), target="species", loss=Loss.cross_entropy)


def test_a_source_flipped_trainable_after_build_train_returns_is_refused_on_model():
  # the caller keeps a live reference to source=, so the re-check runs again in __init__
  src = FrozenParamSource()
  plan = build_train(net=MyNet(), source=src, target="species", loss=Loss.cross_entropy)
  src.w.requires_grad_(True)
  with pytest.raises(ValueError, match="trainable parameter 'w'"):
    plan.model()


def test_a_trainable_submodule_attached_after_build_train_returns_is_refused_on_model():
  src = FrozenParamSource()
  plan = build_train(net=MyNet(), source=src, target="species", loss=Loss.cross_entropy)
  src.extra = nn.Linear(1, 1)
  with pytest.raises(ValueError, match="trainable parameter 'extra.weight'"):
    plan.model()


def test_a_source_annotating_no_dataset_is_refused():
  class NoDataset(ifed.Source):
    def forward(self, data: torch.Tensor) -> Dict[str, torch.Tensor]:
      return {"x": data}

  with pytest.raises(ValueError, match="annotates none"):
    build_train(net=MyNet(), source=NoDataset(), target="species", loss=Loss.cross_entropy)


def test_an_object_source_reads_four_datasets_in_annotation_order():
  class A(Dataset):
    a = Float()

  class B(Dataset):
    b = Float()

  class C(Dataset):
    c = Float()

  class D(Dataset):
    d = Float()

  class FourDatasets(ifed.Source):
    def forward(self, a: A, b: B, c: C, d: D) -> Dict[str, torch.Tensor]:
      return a.tensors()

  plan = build_train(net=MyNet(), source=FourDatasets(), target="a", loss=Loss.cross_entropy)
  assert _body(plan, "source") == "return _IFED_PERMUTE(self.src(d0, d1, d2, d3))"
  assert type(plan.model())._ifed_local.datasets == (A, B, C, D)


def test_a_source_returning_the_wrong_type_is_refused():
  class WrongReturn(ifed.Source):
    def forward(self, data: Iris) -> torch.Tensor:
      return data.tensors()["sepal_length"]

  with pytest.raises(ValueError, match=r"Dict\[str, torch.Tensor\]"):
    build_train(net=MyNet(), source=WrongReturn(), target="species", loss=Loss.cross_entropy)


def test_a_source_with_no_return_annotation_at_all_is_refused():
  class NoReturnAnnotation(ifed.Source):
    def forward(self, data: Iris):
      return data.tensors()

  with pytest.raises(ValueError, match=r"Dict\[str, torch.Tensor\]"):
    build_train(
      net=MyNet(), source=NoReturnAnnotation(), target="species", loss=Loss.cross_entropy,
    )


def test_a_frozen_parameter_and_a_buffer_on_the_source_are_not_refused():
  plan = build_train(
    net=MyNet(), source=FrozenParamSource(), target="species", loss=Loss.cross_entropy,
  )
  torch.jit.script(plan.model())


def test_a_frozen_parameter_and_a_buffer_on_the_source_round_trip_through_the_scripted_model():
  src = FrozenParamSource()
  src.w.copy_(torch.tensor([7.0]))
  src.scale.copy_(torch.tensor([2.5]))
  plan = build_train(net=MyNet(), source=src, target="species", loss=Loss.cross_entropy)
  scripted = torch.jit.script(plan.model())
  tmp = tempfile.mktemp(suffix=".pt")
  try:
    torch.jit.save(scripted, tmp)
    reloaded = torch.jit.load(tmp)
    assert reloaded.src.w.item() == pytest.approx(7.0)
    assert reloaded.src.scale.item() == pytest.approx(2.5)
  finally:
    if os.path.exists(tmp):
      os.remove(tmp)


def test_only_nets_parameters_are_seeded():
  plan = build_train(
    net=LinearNet(), source=FrozenParamSource(), target="species", loss=Loss.cross_entropy,
    strategy=FedSgd(),
  )
  assert sorted(plan.init().params) == ["fc.bias", "fc.weight"]


def test_plan_loss_does_not_mutate_the_callers_source_object():
  src = FrozenParamSource()
  plan = build_train(
    net=LinearNet(), source=src, target="species", loss=Loss.cross_entropy,
    strategy=FedSgd(), batch_size=None, shuffle=False,
  )
  rows = [
    {"sepal_length": 5.1, "sepal_width": 3.5, "petal_length": 1.4, "petal_width": 0.2,
     "species": 0},
  ] * 4
  plan.loss(plan.init().params, ifed.BuiltInDataset("Iris", rows))
  assert src.training is True
  assert src.scale.device.type == "cpu"
  assert plan.model._ifed_local.model.src is not src


@pytest.mark.skipif(not torch.backends.mps.is_available(), reason="no MPS device on this machine")
def test_plan_loss_on_another_device_does_not_move_the_callers_source_object():
  src = FrozenParamSource()
  plan = build_train(
    net=LinearNet(), source=src, target="species", loss=Loss.cross_entropy,
    strategy=FedSgd(), batch_size=None, shuffle=False,
  )
  rows = [
    {"sepal_length": 5.1, "sepal_width": 3.5, "petal_length": 1.4, "petal_width": 0.2,
     "species": 0},
  ] * 4
  plan.loss(plan.init().params, ifed.BuiltInDataset("Iris", rows), device="mps")
  assert src.scale.device.type == "cpu"
  assert plan.model._ifed_local.model.src.scale.device.type == "mps"


def test_a_lone_parameter_with_a_written_source_does_not_advise_bare_features():
  class OneField(Dataset):
    only = Integer()

  def one(data: OneField) -> Dict[str, torch.Tensor]:
    return data.tensors()

  with pytest.raises(ValueError, match="Give the net a second parameter") as excinfo:
    build_train(net=MyNet(), source=one, loss=Loss.cross_entropy, target="only")
  assert "Pass features=" not in str(excinfo.value)


def test_tokenizer_kwarg_is_gone():
  with pytest.raises(TypeError, match="unexpected keyword argument 'tokenizer'"):
    build_train(
      net=MyNet(), source=source, target="species", loss=Loss.cross_entropy, tokenizer=None,
    )


def test_features_emb_kwarg_is_gone():
  with pytest.raises(TypeError, match="unexpected keyword argument 'features_emb'"):
    build_train(
      net=MyNet(), source=source, target="species", loss=Loss.cross_entropy,
      features_emb=["x"],
    )


def test_source_is_a_real_base_class_that_adds_nothing_to_nn_module():
  assert ifed.Source is not torch.nn.Module
  assert issubclass(ifed.Source, torch.nn.Module)
  assert set(vars(ifed.Source)) - set(vars(torch.nn.Module)) <= {"__doc__", "__module__"}


def test_emb_names_is_gone():
  assert not hasattr(ifed, "EmbNames")


# --- loss= ---

def test_loss_is_required():
  with pytest.raises(TypeError, match="loss"):
    build_train(net=MyNet(), source=Iris)


@pytest.mark.parametrize("bad", [42, "cross_entropy", None])
def test_loss_must_be_callable(bad):
  with pytest.raises(TypeError, match="loss="):
    _floor(loss=bad)


def test_a_loss_taking_self_is_told_it_takes_none():
  def with_self(self, output: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
    return output.sum()

  with pytest.raises(ValueError, match="takes no self"):
    _floor(loss=with_self)


@pytest.mark.parametrize("arity", [1, 4])
def test_a_loss_of_the_wrong_arity_raises(arity):
  names = ", ".join(f"a{i}: torch.Tensor" for i in range(arity))
  namespace: dict = {"torch": torch}
  exec(f"def fn({names}) -> torch.Tensor:\n  return a0.sum()", namespace)
  with pytest.raises(ValueError, match="2 or 3 parameters"):
    _floor(loss=namespace["fn"])


def test_a_loss_taking_star_args_is_refused():
  """*rest does not say how many arguments the loss wants, and guessing drops data."""
  def fn(output: torch.Tensor, target: torch.Tensor, *rest) -> torch.Tensor:
    return output.sum()

  with pytest.raises(ValueError, match=r"\*rest"):
    _floor(loss=fn)


def test_a_loss_requiring_a_keyword_argument_is_refused_at_build_time():
  def loss(output: torch.Tensor, target: torch.Tensor, *, scale: float) -> torch.Tensor:
    return output.sum() * scale

  with pytest.raises(ValueError, match="build_train.*loss=.*scale"):
    _floor(loss=loss)


@pytest.mark.parametrize("as_module", [False, True])
def test_a_source_requiring_a_keyword_dataset_is_refused_at_build_time(as_module):
  class ExtraKeyword(Dataset):
    value = Float()

  def source(data: Iris, *, extra: ExtraKeyword) -> Dict[str, torch.Tensor]:
    return data.tensors()

  class KeywordSource(ifed.Source):
    def forward(self, data: Iris, *, extra: ExtraKeyword) -> Dict[str, torch.Tensor]:
      return data.tensors()

  with pytest.raises(ValueError, match="build_train.*source=.*positional"):
    build_train(net=MyNet(), source=KeywordSource() if as_module else source,
                loss=Loss.cross_entropy, target="species")


def test_a_source_taking_star_args_is_refused():
  def fn(*datasets) -> Dict[str, torch.Tensor]:
    return datasets[0].tensors()

  with pytest.raises(ValueError, match=r"\*datasets"):
    build_train(net=MyNet(), source=fn, loss=Loss.cross_entropy, target="species")


@pytest.mark.parametrize("shipped", [Loss.cross_entropy, Loss.mse, Loss.bce])
def test_every_shipped_loss_builds(shipped):
  assert _floor(loss=shipped).model is not None


def test_a_shipped_loss_is_an_ordinary_two_argument_function():
  output = torch.tensor([[2.0, 0.0, 0.0], [0.0, 0.0, 2.0]])
  target = torch.tensor([0, 2])
  assert float(Loss.cross_entropy(output, target)) == pytest.approx(0.2395, abs=1e-3)


def test_cross_entropy_on_a_one_column_output_raises_instead_of_a_constant_loss():
  with pytest.raises(ValueError, match="one column per class"):
    Loss.cross_entropy(torch.zeros(4, 1), torch.zeros(4))


def test_bce_reads_the_target_as_a_probability():
  with pytest.raises(ValueError, match="0/1"):
    Loss.bce(torch.zeros(3, 1), torch.tensor([0.0, 1.0, 2.0]))


def test_a_loss_of_your_own_may_take_the_rest_of_the_columns():
  def three(output: torch.Tensor, target: torch.Tensor,
            data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return F.cross_entropy(output, target.long()) * data["petal_width"].mean()

  assert _floor(loss=three).model is not None


# --- evaluate= and metrics= ---

def test_a_bare_callable_evaluate_takes_the_defaults():
  plan = _floor(evaluate=accuracy)
  cfg = _federated_configs[type(plan.model())]
  assert cfg.flow.evaluate.dataset_frac == 0.2
  assert int(cfg.flow.evaluate.stage) == int(EvalStage.AFTER_TRAIN)


def test_no_evaluate_installs_no_evaluate_method():
  assert not hasattr(_floor().model, "evaluate")


def test_evaluate_installs_an_evaluate_method_and_a_source_wrapper():
  model = _floor(evaluate=accuracy).model
  assert hasattr(model, "evaluate")
  assert hasattr(model, "_track")
  assert model.source.__annotations__["d0"] is Iris


def test_an_evaluate_taking_self_is_told_it_takes_none():
  def with_self(self, output, target):
    return {}

  with pytest.raises(ValueError, match="takes no self"):
    _floor(evaluate=with_self)


def test_an_evaluate_of_the_wrong_arity_raises():
  namespace: dict = {}
  exec("def fn(a, b, data, more):\n  return {}", namespace)
  with pytest.raises(ValueError, match="2 or 3 parameters"):
    _floor(evaluate=namespace["fn"])


def test_an_evaluate_of_output_and_target_alone_needs_no_ctx():
  def two(output: torch.Tensor, target: torch.Tensor) -> Dict[str, float]:
    return {"acc": 1.0}

  assert _floor(evaluate=two).model is not None


def test_an_evaluate_may_take_data_without_ctx():
  def with_data(output: torch.Tensor, target: torch.Tensor,
                data: Dict[str, torch.Tensor]) -> Dict[str, float]:
    return {"acc": float(data["petal_width"].mean().item())}

  assert _floor(evaluate=with_data).model is not None


def test_an_evaluate_asking_for_the_stage_is_told_where_to_read_it():
  def staged(output: torch.Tensor, target: torch.Tensor, ctx: EvalContext) -> Dict[str, float]:
    return {}

  with pytest.raises(ValueError, match="would never be filled"):
    _floor(evaluate=staged)


def test_an_evaluate_asking_for_a_name_nothing_fills_raises():
  def odd(output: torch.Tensor, target: torch.Tensor, weights: Dict[str, float]) -> Dict[str, float]:
    return {}

  with pytest.raises(ValueError, match="would never be filled"):
    _floor(evaluate=odd)


@pytest.mark.parametrize("bad", [0.0, 1.0, 1.5, -0.1, 1, "0.3"])
def test_holdout_must_be_a_fraction(bad):
  with pytest.raises(ValueError, match="holdout"):
    _floor(evaluate=Evaluate(accuracy, holdout=bad))


def test_at_none_would_schedule_nothing_and_raises():
  with pytest.raises(ValueError, match="never run"):
    _floor(evaluate=Evaluate(accuracy, at=EvalStage.NONE))


def test_at_takes_a_combination_of_stages():
  plan = _floor(evaluate=Evaluate(accuracy, at=EvalStage.BEFORE_TRAIN | EvalStage.AFTER_TRAIN))
  cfg = _federated_configs[type(plan.model())]
  assert int(cfg.flow.evaluate.stage) == 5


def test_at_must_be_an_eval_stage():
  with pytest.raises((TypeError, ValueError), match="at="):
    _floor(evaluate=Evaluate(accuracy, at="after_train"))


def test_a_non_evaluate_non_callable_is_named_for_what_it_is():
  with pytest.raises(TypeError, match="evaluate="):
    _floor(evaluate=42)


@pytest.mark.parametrize("bad", [42, "metrics", MulticlassMetrics])
def test_metrics_must_be_a_metrics_instance(bad):
  with pytest.raises(TypeError, match="metrics="):
    _floor(metrics=bad)


def test_an_accumulator_with_update_gets_it_called_and_a_plain_one_does_not():
  with_update = _floor(evaluate=accuracy, metrics=MulticlassMetrics(3)).model
  without = _floor(evaluate=accuracy, metrics=Metrics().register(avg=["acc"])).model
  assert "update" in with_update._track.__code__.co_names
  assert "update" not in without._track.__code__.co_names


# --- how a score reduces ---

def test_an_unregistered_score_raises_instead_of_guessing():
  m = Metrics()
  ctx = EvalContext(4, -1, False, False, True)
  with pytest.raises(ValueError, match="not registered"):
    m.track("acc", 1.0, ctx, 3.0)


def test_avg_makes_the_score_a_row_weighted_average():
  m = Metrics().register(avg=["acc"])
  ctx = EvalContext(4, -1, False, False, True)
  m.track("acc", 1.0, ctx, 3.0)
  m.track("acc", 0.0, ctx, 1.0)
  assert m.collect().scalars["after_train_acc_avg"] == pytest.approx(0.75)


def test_one_register_call_takes_several_names():
  m = Metrics().register(sum=["hits", "misses"])
  ctx = EvalContext(4, -1, False, False, True)
  m.track("hits", 2.0, ctx)
  m.track("misses", 1.0, ctx)
  scalars = m.collect().scalars
  assert scalars["after_train_hits_sum"] == 2.0
  assert scalars["after_train_misses_sum"] == 1.0


def test_evaluating_with_nothing_registered_raises_at_build_time():
  with pytest.raises(ValueError, match="registered on metrics="):
    build_train(net=MyNet(), source=source, target="species", loss=Loss.cross_entropy,
                evaluate=accuracy)


def test_an_accumulator_that_only_registers_a_histogram_is_enough():
  plan = _floor(evaluate=accuracy, metrics=Metrics().register(histogram=["classes"]))
  assert plan.model is not None


def test_registering_no_name_raises():
  with pytest.raises(ValueError, match="at least one"):
    Metrics().register(avg=[])


def test_sum_adds_the_score_up_instead():
  m = Metrics().register(sum=["errors"])
  ctx = EvalContext(4, -1, False, False, True)
  m.track("errors", 2.0, ctx, 10.0)
  m.track("errors", 3.0, ctx, 10.0)
  assert m.collect().scalars["after_train_errors_sum"] == 5.0


def test_min_and_max_keep_the_edges():
  m = Metrics().register(min=["low"], max=["high"])
  ctx = EvalContext(4, -1, False, False, True)
  for value in (0.5, 0.1, 0.9):
    m.track("low", value, ctx)
    m.track("high", value, ctx)
  scalars = m.collect().scalars
  assert scalars["after_train_low_min"] == 0.1
  assert scalars["after_train_high_max"] == 0.9


def test_an_unweighted_average_ignores_the_row_count():
  m = Metrics().register(avg=["balance"], weighted=False)
  ctx = EvalContext(4, -1, False, False, True)
  m.track("balance", 1.0, ctx, 99.0)
  m.track("balance", 0.0, ctx, 1.0)
  bundle = m.collect()
  assert bundle.scalars["after_train_balance_avg"] == pytest.approx(0.5)
  assert bundle.avg_weights["after_train_balance_avg"] == 2.0


def test_an_unweighted_score_gives_every_agent_one_vote():
  big = Metrics().register(avg=["balance"], weighted=False)
  small = Metrics().register(avg=["balance"], weighted=False)
  ctx = EvalContext(4, -1, False, False, True)
  big.track("balance", 1.0, ctx, 1000.0)
  small.track("balance", 0.0, ctx, 1.0)
  merged, _ = aggregate_metrics([big.collect(), small.collect()])
  assert merged.scalars["after_train_balance"] == pytest.approx(0.5)


def test_one_register_call_takes_every_kind():
  m = Metrics().register(avg=["acc"], sum=["hits"], min=["low"], max=["high"],
                         histogram=["classes"])
  assert sorted(m.registered()) == ["acc", "classes", "high", "hits", "low"]


def test_a_second_call_holds_the_unweighted_names():
  m = Metrics().register(avg=["acc"]).register(avg=["balance"], weighted=False)
  ctx = EvalContext(4, -1, False, False, True)
  m.track("acc", 1.0, ctx, 99.0)
  m.track("acc", 0.0, ctx, 1.0)
  m.track("balance", 1.0, ctx, 99.0)
  m.track("balance", 0.0, ctx, 1.0)
  scalars = m.collect().scalars
  assert scalars["after_train_acc_avg"] == pytest.approx(0.99)
  assert scalars["after_train_balance_avg"] == pytest.approx(0.5)


def test_registering_no_kind_at_all_raises():
  with pytest.raises(ValueError, match="at least one of avg=, sum=, min=, max="):
    Metrics().register()


def test_a_kind_takes_its_names_as_a_plain_list_and_nothing_else():
  with pytest.raises(TypeError, match=r"register\(sum=\.\.\.\) takes a plain list"):
    Metrics().register(sum={"hits": True})
  with pytest.raises(TypeError, match=r"register\(avg=\.\.\.\) takes a plain list"):
    Metrics().register(avg={"balance": False})
  with pytest.raises(TypeError, match=r"register\(avg=\.\.\.\) takes metric names, got tuple"):
    Metrics().register(avg=[("balance", {"weighted": False})])


def test_weighted_false_needs_an_average_to_apply_to():
  with pytest.raises(TypeError, match=r"register\(weighted=False\) says how this call's avg="):
    Metrics().register(sum=["hits"], histogram=["classes"], weighted=False)


def test_weighted_rides_alongside_the_kinds_that_carry_no_weight():
  m = Metrics().register(avg=["balance"], sum=["hits"], weighted=False)
  ctx = EvalContext(4, -1, False, False, True)
  m.track("balance", 1.0, ctx, 99.0)
  m.track("balance", 0.0, ctx, 1.0)
  m.track("hits", 3.0, ctx, 99.0)
  m.track("hits", 4.0, ctx, 1.0)
  scalars = m.collect().scalars
  assert scalars["after_train_balance_avg"] == pytest.approx(0.5)
  assert scalars["after_train_hits_sum"] == 7.0


def test_one_name_as_a_bare_string_is_refused_before_it_becomes_letters():
  with pytest.raises(TypeError, match=r"takes the names as a list, not one string"):
    Metrics().register(avg="acc")


def test_weighted_takes_only_true_or_false():
  with pytest.raises(TypeError, match="takes True or False"):
    Metrics().register(avg=["acc"], weighted="yes")


def test_the_histogram_option_takes_the_bin_boundaries_as_a_list():
  with pytest.raises(TypeError, match="bin boundaries as a list"):
    Metrics().register(histogram={"classes": 4})


def test_the_same_name_cannot_reduce_two_ways():
  m = Metrics().register(sum=["errors"])
  with pytest.raises(ValueError, match="already registered"):
    m.register(max=["errors"])


@pytest.mark.parametrize("registration,error", [
  ({"avg": ["pending", 42]}, TypeError),
  ({"avg": ["pending"], "sum": ["pending"]}, ValueError),
  ({"sum": ["pending", "existing"]}, ValueError),
  ({"avg": ["pending"], "min": []}, ValueError),
  ({"avg": ["pending"], "sum": ["after_train_invalid"]}, ValueError),
  ({"avg": ["pending"], "histogram": {"bins": [0.0, "invalid"]}}, ValueError),
])
def test_failed_registration_leaves_no_partial_names(registration, error):
  m = Metrics().register(avg=["existing"])
  with pytest.raises(error):
    m.register(**registration)
  assert m.registered() == ["existing"]
  assert m.register(sum=["pending"]) is m
  m.track("pending", 3.0, EvalContext(0))
  assert m.collect().scalars == {"pending_sum": 3.0}


def test_failed_registration_preserves_existing_histogram_boundaries():
  m = Metrics().register(histogram={"latency": [0.0, 1.0], "size": [0.0, 10.0]})
  with pytest.raises(ValueError):
    m.register(histogram={"latency": [0.0, 0.5, 1.0], "size": [0.0, "invalid"]})
  m.track("latency", [2.0], EvalContext(0))
  m.track("size", [3.0], EvalContext(0))
  bundle = m.collect()
  assert bundle.histograms == {"latency": [2.0], "size": [3.0]}
  assert bundle.histogram_edges == {"latency": [0.0, 1.0], "size": [0.0, 10.0]}


def test_registering_a_name_the_accumulator_owns_raises():
  with pytest.raises(ValueError, match="reserved"):
    MulticlassMetrics(3).register(sum=["correct"])


def test_registering_a_stage_prefixed_name_raises():
  with pytest.raises(ValueError, match="stage prefix"):
    Metrics().register(sum=["after_train_errors"])


def test_registering_the_same_reduction_twice_is_fine():
  m = Metrics().register(sum=["errors"]).register(sum=["errors"])
  assert m is not None


# --- histograms ---

def test_a_registered_histogram_takes_a_count_vector():
  m = Metrics().register(histogram={"scores": [0.0, 0.5, 1.0]})
  ctx = EvalContext(4, -1, False, False, True)
  m.track("scores", [1.0, 2.0], ctx)
  m.track("scores", [3.0, 0.0], ctx)
  bundle = m.collect()
  assert bundle.histograms["after_train_scores"] == [4.0, 2.0]
  assert bundle.histogram_edges["after_train_scores"] == [0.0, 0.5, 1.0]


def test_an_unregistered_histogram_raises():
  m = Metrics()
  with pytest.raises(ValueError, match="histogram="):
    m.track("scores", [1.0], EvalContext(4, -1, False, False, True))


def test_a_histogram_cannot_be_returned_as_a_number():
  m = Metrics().register(histogram=["scores"])
  ctx = EvalContext(4, -1, False, False, True)
  with pytest.raises(ValueError, match="registered as a histogram"):
    m.track("scores", 1.0, ctx)


def test_a_scalar_cannot_be_returned_as_a_list():
  m = Metrics().register(avg=["acc"])
  ctx = EvalContext(4, -1, False, False, True)
  with pytest.raises(ValueError, match="not a list"):
    m.track("acc", [1.0], ctx)


def test_a_registered_scalar_takes_an_int_as_an_ordinary_score():
  m = Metrics().register(sum=["hits"])
  ctx = EvalContext(4, -1, False, False, True)
  m.track("hits", 3, ctx)
  assert m.collect().scalars["after_train_hits_sum"] == 3.0


def test_an_int_score_still_cannot_fill_a_histogram():
  m = Metrics().register(histogram=["scores"])
  ctx = EvalContext(4, -1, False, False, True)
  with pytest.raises(ValueError, match="registered as a histogram"):
    m.track("scores", 3, ctx)


def test_histograms_from_two_agents_add_up_bin_by_bin():
  ctx = EvalContext(4, -1, False, False, True)
  bundles = []
  for counts in ([1.0, 2.0], [10.0, 20.0]):
    m = Metrics().register(histogram=["scores"])
    m.track("scores", counts, ctx)
    bundles.append(m.collect())
  merged, _ = aggregate_metrics(bundles)
  assert merged.histograms["after_train_scores"] == [11.0, 22.0]


def test_rows_are_permuted_only_when_a_holdout_is_drawn_from_them():
  from ifed.builder.hooks import _asis, _permute
  assert _floor().model.source.__globals__["_IFED_PERMUTE"] is _asis
  plan = _floor(evaluate=accuracy, metrics=Metrics().register(avg=["acc"]))
  assert plan.model.source.__globals__["_IFED_PERMUTE"] is _permute


def test_an_evaluate_may_return_a_histogram_in_the_dict():
  def spread(output: torch.Tensor, target: torch.Tensor) -> Scores:
    return {"acc": 1.0, "scores": [float(output.sum().item())]}

  metrics = Metrics().register(avg=["acc"], histogram=["scores"])
  model = _floor(evaluate=spread, metrics=metrics).model
  assert "evaluate" in dir(model)


# --- strategy= ---

@pytest.mark.parametrize("phase", ["init", "prepare", "aggregate", "finalize"])
def test_a_strategy_phase_that_is_not_callable_raises(phase):
  strategy = FedAvg()
  setattr(strategy, phase, 42)
  with pytest.raises(ValueError, match=f"no callable {phase}"):
    _floor(strategy=strategy)


def test_strategy_missing_a_phase_raises():
  class Half:
    def init(self):
      ...

    def prepare(self, server_state):
      ...

  with pytest.raises(ValueError, match="no callable aggregate"):
    _floor(strategy=Half())


@pytest.mark.parametrize("phase", ["init", "prepare", "aggregate", "finalize"])
def test_a_strategy_phase_requiring_a_keyword_argument_is_refused_at_build_time(phase):
  def callback(self, *args: List[AgentState], scale):
    return None

  strategy = FedAvg()
  setattr(strategy, phase, callback.__get__(strategy))
  with pytest.raises(ValueError, match=f"the {phase} phase.*scale"):
    _floor(strategy=strategy)


def test_a_strategy_phase_can_have_an_optional_keyword_argument():
  class Configured(FedAvg):
    def init(self, *, initial_round=7) -> ServerState:
      return super().init()._replace(round=initial_round)

  assert _floor(strategy=Configured()).init().round == 7


@pytest.mark.parametrize("phase,extra", [("init", 1), ("prepare", 2), ("finalize", 3)])
def test_a_strategy_phase_whose_arity_does_not_match_its_call_raises(phase, extra):
  names = ", ".join(f"a{i}" for i in range(extra))
  namespace: dict = {}
  exec(f"def fn(self, {names}):\n  return None", namespace)
  strategy = FedAvg()
  setattr(strategy, phase, namespace["fn"].__get__(strategy))
  with pytest.raises(ValueError, match=f"the {phase} phase"):
    _floor(strategy=strategy)


def test_an_aggregate_without_a_generic_annotation_raises_at_build_time():
  class Unannotated(FedAvg):
    def aggregate(self, agent_states):
      return super().aggregate(agent_states)

  with pytest.raises(ValueError, match="generic like 'list"):
    _floor(strategy=Unannotated())


def test_a_fedavg_subclass_overriding_one_phase_supplies_the_other_three():
  class Shifted(FedAvg):
    def finalize(self, aggr_state: AggrState, inter_state) -> ServerState:
      return ServerState(
        params=aggr_state.params, round=inter_state.round + 10, metrics=aggr_state.metrics,
      )

  plan = _floor(strategy=Shifted())
  assert plan.finalize.__func__ is Shifted.finalize
  assert plan.init.__func__ is FedAvg.init


def test_the_signature_names_one_shared_fedavg_and_no_build_mutates_it():
  default = build_train.__kwdefaults__["strategy"]
  assert isinstance(default, FedAvg)
  before = (default.weighted, default.local_epochs, default.optimizer)
  _floor()
  assert (default.weighted, default.local_epochs, default.optimizer) == before


def test_two_default_builds_do_not_share_one_optimizer():
  first = _floor().model()
  second = _floor().model()
  first_optimizer = _federated_configs[type(first)].flow.optimizer
  second_optimizer = _federated_configs[type(second)].flow.optimizer
  assert first_optimizer is not second_optimizer
  first_optimizer.lr = 0.5
  assert second_optimizer.lr != 0.5


def test_two_strategies_do_not_share_one_default_optimizer():
  first, second = FedAvg(), FedAvg()
  assert first.optimizer is not second.optimizer
  first.optimizer.lr = 0.5
  assert second.optimizer.lr != 0.5


@pytest.mark.parametrize("bad", [42, "sgd", Optimizer.Sgd])
def test_the_strategys_optimizer_must_be_an_optimizer_instance(bad):
  strategy = FedAvg()
  strategy.optimizer = bad
  with pytest.raises(TypeError, match="strategy.optimizer"):
    _floor(strategy=strategy)


def test_a_strategy_declaring_no_optimizer_gets_sgd():
  class Bare(FedAvg):
    def __init__(self):
      self.weighted = True

  cfg = _federated_configs[type(_floor(strategy=Bare()).model())]
  assert isinstance(cfg.flow.optimizer, Optimizer.Sgd)
  assert cfg.flow.local_epochs == 1


def test_fedsgd_sets_the_optimizer_to_none_and_one_local_epoch():
  strategy = FedSgd(MyNet().state_dict())
  cfg = _federated_configs[type(_floor(strategy=strategy).model())]
  assert cfg.flow.optimizer is None
  assert cfg.flow.local_epochs == 1


def test_fedsgd_needs_no_seed_because_the_builder_takes_it_off_the_net():
  net = MyNet()
  seed = _with_net(net, strategy=FedSgd()).init().params
  assert sorted(seed) == sorted(name for name, _ in net.named_parameters())
  for name, value in net.named_parameters():
    assert torch.equal(seed[name], value)


def test_a_frozen_parameter_stays_out_of_the_seed_as_it_does_out_of_the_gradients():
  net = MyNet()
  net.fc2.bias.requires_grad_(False)
  seed = _with_net(net, strategy=FedSgd()).init().params
  assert "fc2.bias" not in seed
  assert "fc2.weight" in seed


def test_the_seed_is_a_copy_so_moving_the_net_afterwards_leaves_it_where_it_was():
  net = MyNet()
  seed = _with_net(net, strategy=FedSgd()).init().params
  with torch.no_grad():
    net.fc1.weight.add_(1.0)
  assert not torch.equal(seed["fc1.weight"], net.fc1.weight)


def test_the_builder_leaves_the_strategy_instance_it_was_handed_alone():
  strategy = FedSgd()
  _with_net(MyNet(), strategy=strategy)
  assert strategy.seed is None


def test_two_plans_off_one_fedsgd_seed_from_their_own_net():
  strategy = FedSgd()
  first, second = MyNet(), MyNet()
  one = _with_net(first, strategy=strategy).init().params
  two = _with_net(second, strategy=strategy).init().params
  assert torch.equal(one["fc1.weight"], first.fc1.weight)
  assert torch.equal(two["fc1.weight"], second.fc1.weight)
  assert not torch.equal(one["fc1.weight"], two["fc1.weight"])


def test_a_seed_you_pass_yourself_wins_over_the_net():
  chosen = MyNet().state_dict()
  assert _with_net(MyNet(), strategy=FedSgd(chosen)).init().params is chosen


def test_an_export_callable_on_the_strategy_is_not_picked_up():
  def write(state, out_dir):
    ...

  strategy = FedAvg()
  strategy.export = write
  assert _floor(strategy=strategy).export is None


def test_a_non_callable_export_on_the_strategy_is_not_rejected_either():
  strategy = FedAvg()
  strategy.export = 42
  assert _floor(strategy=strategy).export is None


def test_input_dir_must_be_a_path():
  with pytest.raises(TypeError, match="input_dir"):
    _floor(input_dir=42)


def test_input_dir_that_does_not_exist_raises():
  with pytest.raises(ValueError, match="not a directory"):
    _floor(input_dir="/tmp/ifed-no-such-input-dir")


def test_input_dir_reaches_the_plan_absolute(tmp_path):
  assert _floor(input_dir=tmp_path).input_dir == os.path.realpath(str(tmp_path))


def test_input_dir_needs_no_init_of_your_own(tmp_path):
  # it is where the whole build stands, so a default init reading nothing is no error
  assert _floor(strategy=FedAvg(), input_dir=str(tmp_path)).input_dir is not None


def test_a_strategy_input_dir_attribute_is_not_read(tmp_path):
  strategy = FedAvg()
  strategy.input_dir = str(tmp_path)
  assert _floor(strategy=strategy).input_dir is None


# --- the caller passed the wrong kind of thing ---

def test_net_must_be_an_nn_module():
  with pytest.raises(TypeError, match="nn.Module"):
    build_train(net=MyNet, source=Iris, loss=Loss.cross_entropy)


@pytest.mark.parametrize("bad", [0, -1, 1.5, True, "32"])
def test_batch_size_must_be_a_positive_int_or_none(bad):
  with pytest.raises(TypeError, match="batch_size="):
    _floor(batch_size=bad)


def test_batch_size_none_is_one_full_batch():
  cfg = _federated_configs[type(_floor(batch_size=None).model())]
  assert cfg.batch_size is None


def test_shuffle_must_be_a_bool():
  with pytest.raises(TypeError, match="shuffle="):
    _floor(shuffle=1)


# --- FedAvg in isolation ---

def _agent(params, n_sum=None, weights=None):
  scalars: Dict[str, float] = {} if n_sum is None else {"n_sum": float(n_sum)}
  return AgentState(
    params=params,
    metrics=MetricsBundle(scalars=scalars, histograms={}, avg_weights=weights or {}),
  )


def _p(value, key="w"):
  return {key: torch.tensor([float(value)])}


def test_fedavg_weighted_raises_when_no_agent_reports_n_sum():
  with pytest.raises(ValueError, match="reported\nnone|reported none"):
    FedAvg().aggregate([_agent(_p(1.0)), _agent(_p(3.0))])


def test_fedavg_weighted_raises_when_every_n_sum_is_zero():
  with pytest.raises(ValueError, match="no agent with rows to average"):
    FedAvg().aggregate([_agent(_p(1.0), 0), _agent(_p(3.0), 0)])


def test_fedavg_weighted_skips_an_agent_reporting_a_negative_n_sum():
  with pytest.warns(RuntimeWarning, match="negative"):
    out = FedAvg().aggregate([_agent(_p(1.0), -5), _agent(_p(3.0), 5)])
  assert float(out.params["w"]) == pytest.approx(3.0)


def test_fedavg_weighted_skips_an_agent_reporting_a_non_finite_n_sum():
  with pytest.warns(RuntimeWarning, match="not finite"):
    out = FedAvg().aggregate([_agent(_p(1.0), float("inf")), _agent(_p(3.0), 5)])
  assert float(out.params["w"]) == pytest.approx(3.0)


def test_fedavg_weighted_raises_when_every_reported_n_is_unusable():
  with pytest.raises(ValueError, match="FedAvg has no agent metrics it can pool"):
    FedAvg().aggregate([_agent(_p(1.0), -5), _agent(_p(3.0), float("nan"))])


def test_fedavg_names_why_it_skipped_each_agent_of_a_round_with_none_left():
  with pytest.raises(ValueError, match=r"0: .*negative.*1: .*not finite"):
    FedAvg().aggregate([_agent(_p(1.0), -5), _agent(_p(3.0), float("nan"))])


def test_fedavg_weighted_averages_by_n_sum():
  light = {"w": torch.tensor([0.0]), "b": torch.tensor([10.0])}
  heavy = {"w": torch.tensor([4.0]), "b": torch.tensor([20.0])}
  out = FedAvg().aggregate([_agent(light, 1), _agent(heavy, 3)])
  assert sorted(out.params) == ["b", "w"]
  assert float(out.params["w"]) == pytest.approx(3.0)
  assert float(out.params["b"]) == pytest.approx(17.5)


def test_fedavg_reads_the_row_count_through_the_bundle_not_a_literal_suffix():
  # the reduction suffix is the bundle's business: FedAvg asks for 'n' and takes what it gets
  light = AgentState(params=_p(0.0), metrics=MetricsBundle(scalars={"n": 1.0}, histograms={}))
  heavy = AgentState(params=_p(4.0), metrics=MetricsBundle(scalars={"n": 3.0}, histograms={}))
  out = FedAvg().aggregate([light, heavy])
  assert float(out.params["w"]) == pytest.approx(3.0)


def test_fedavg_unweighted_weights_equally_when_no_agent_reports_n_sum():
  out = FedAvg(weighted=False).aggregate([_agent(_p(0.0)), _agent(_p(4.0))])
  assert float(out.params["w"]) == pytest.approx(2.0)


def test_fedavg_unweighted_drops_zero_row_agents_instead_of_averaging_them_in():
  with pytest.warns(RuntimeWarning, match="no rows"):
    out = FedAvg(weighted=False).aggregate([_agent(_p(0.0), 0), _agent(_p(4.0), 9)])
  assert float(out.params["w"]) == pytest.approx(4.0)


def test_fedavg_unweighted_raises_when_every_n_sum_is_zero():
  with pytest.raises(ValueError, match="no agent with rows to average"):
    FedAvg(weighted=False).aggregate([_agent(_p(1.0), 0)])


def test_fedavg_aggregate_on_an_empty_agent_list_raises_value_error_not_index_error():
  with pytest.raises(ValueError, match="of the 0 agents"):
    FedAvg().aggregate([])


@pytest.mark.parametrize("broken", [float("nan"), float("inf")])
def test_fedavg_skips_the_agent_whose_params_are_not_finite(broken):
  with pytest.warns(RuntimeWarning, match="not finite"):
    out = FedAvg().aggregate([_agent(_p(broken), 99), _agent(_p(1.0), 1)])
  assert float(out.params["w"]) == pytest.approx(1.0)


def test_fedavg_skips_the_agent_that_sent_no_params():
  with pytest.warns(RuntimeWarning, match="no params"):
    out = FedAvg().aggregate([_agent(_p(1.0), 1), _agent(None, 99)])
  assert float(out.params["w"]) == pytest.approx(1.0)


def test_fedavg_drops_the_metrics_of_an_agent_whose_params_it_skipped():
  # skipping is all-or-nothing: the round reports the rows that shaped the model, and no others
  with pytest.warns(RuntimeWarning):
    out = FedAvg().aggregate([_agent(_p(1.0), 10), _agent(None, 30)])
  assert out.metrics.scalars["n"] == 10.0


def test_fedavg_raises_when_no_agent_of_the_round_is_usable():
  with pytest.raises(ValueError, match="no agent result it can average"):
    FedAvg().aggregate([_agent(None, 1), _agent(_p(float("nan")), 1)])


def test_fedavg_skips_the_minority_that_disagrees_on_parameter_names():
  with pytest.warns(RuntimeWarning, match="majority"):
    out = FedAvg().aggregate(
      [_agent(_p(1.0, "a"), 1), _agent(_p(3.0, "a"), 1), _agent(_p(100.0, "b"), 98)]
    )
  assert list(out.params) == ["a"]
  assert float(out.params["a"]) == pytest.approx(2.0)


def test_fedavg_raises_when_agents_disagree_on_parameter_names():
  with pytest.raises(ValueError, match="different parameter names"):
    FedAvg().aggregate([_agent(_p(1.0, "a"), 1), _agent(_p(1.0, "b"), 1)])


def test_fedavg_raises_when_agents_disagree_on_a_broadcastable_shape():
  left = {"w": torch.zeros(3)}
  right = {"w": torch.zeros(1)}
  with pytest.raises(ValueError, match="different parameter shapes"):
    FedAvg().aggregate([_agent(left, 1), _agent(right, 1)])


def test_fedavg_raises_when_agents_disagree_on_parameter_dtype():
  left = {"w": torch.zeros(2, dtype=torch.float32)}
  right = {"w": torch.zeros(2, dtype=torch.float64)}
  with pytest.raises(ValueError, match="different parameter shapes or dtypes"):
    FedAvg().aggregate([_agent(left, 1), _agent(right, 1)])


# --- one agent's bundle must not fail the round either ---

def _bundled(value, scalars, histograms=None, weights=None):
  return AgentState(
    params=_p(value),
    metrics=MetricsBundle(
      scalars=scalars, histograms=histograms or {}, avg_weights=weights or {},
    ),
  )


def test_fedavg_skips_an_agent_whose_scalar_keys_differ_from_the_majority():
  full = {"n_sum": 10.0, "loss_sum": 1.0}
  with pytest.warns(RuntimeWarning, match="majority"):
    out = FedAvg().aggregate([
      _bundled(1.0, dict(full)), _bundled(3.0, dict(full)), _bundled(100.0, {"n_sum": 980.0}),
    ])
  assert out.metrics.scalars == {"n": 20.0, "loss": 2.0}
  # the off-majority agent's params are out of the average with its bundle, 980 rows and all
  assert float(out.params["w"]) == pytest.approx(2.0)


def test_fedavg_skips_an_agent_whose_histogram_length_differs_from_the_majority():
  with pytest.warns(RuntimeWarning, match="majority"):
    out = FedAvg().aggregate([
      _bundled(1.0, {"n_sum": 1.0}, {"h": [1.0, 2.0]}),
      _bundled(3.0, {"n_sum": 1.0}, {"h": [1.0, 2.0]}),
      _bundled(100.0, {"n_sum": 98.0}, {"h": [1.0, 2.0, 3.0]}),
    ])
  assert out.metrics.histograms["h"] == [2.0, 4.0]
  assert float(out.params["w"]) == pytest.approx(2.0)


def test_fedavg_skips_an_agent_reporting_an_avg_weight_that_cannot_pool():
  with pytest.warns(RuntimeWarning, match="avg weight"):
    out = FedAvg().aggregate([
      _bundled(1.0, {"n_sum": 1.0, "loss_avg": 4.0}, weights={"loss_avg": 1.0}),
      _bundled(100.0, {"n_sum": 98.0, "loss_avg": 9.0}, weights={"loss_avg": -1.0}),
    ])
  assert out.metrics.scalars["loss"] == pytest.approx(4.0)
  assert float(out.params["w"]) == pytest.approx(1.0)


def test_fedavg_leaves_a_two_way_metric_split_to_the_bundle_check():
  # two agents, two schemas: no majority, so the precise ragged-key error stands
  with pytest.raises(ValueError, match="key sets differ"):
    FedAvg().aggregate([_bundled(1.0, {"n_sum": 1.0}), _bundled(3.0, {"n_sum": 1.0, "x_sum": 1.0})])


@pytest.mark.parametrize("strategy", [MetricAgg, FedAvg, FedSgd])
@pytest.mark.parametrize("value", [float("nan"), float("inf"), float("-inf")])
@pytest.mark.parametrize("kind", ["avg", "sum", "min", "max", "histogram"])
def test_nonfinite_metrics_skip_the_whole_agent_contribution(strategy, value, kind):
  key = "score_" + ("sum" if kind == "histogram" else kind)
  good = _bundled(2.0, {"n_sum": 10.0, key: 4.0}, {"distribution": [1.0, 2.0]})
  bad = _bundled(
    100.0, {"n_sum": 90.0, key: 100.0 if kind == "histogram" else value},
    {"distribution": [value, 3.0] if kind == "histogram" else [100.0, 200.0]},
  )
  metric = "distribution" if kind == "histogram" else key
  with pytest.warns(RuntimeWarning, match=f"1: .*not finite.*{metric}"):
    result = strategy().aggregate([good, bad])
  assert result.metrics.scalars == {"n": 10.0, "score": 4.0}
  assert result.metrics.histograms == {"distribution": [1.0, 2.0]}
  if result.params is not None:
    assert result.params["w"].item() == pytest.approx(2.0)


def test_nonfinite_metrics_do_not_vote_for_the_majority_schema():
  agents = [
    _bundled(1.0, {"n_sum": 1.0, "other_avg": float("nan")}),
    _bundled(2.0, {"n_sum": 10.0, "score_avg": 4.0}),
    _bundled(1.0, {"n_sum": 1.0, "other_avg": float("inf")}),
  ]
  with pytest.warns(RuntimeWarning, match="not finite"):
    result = MetricAgg(max_skipped=2 / 3).aggregate(agents)
  assert result.metrics.scalars == {"n": 10.0, "score": 4.0}


@pytest.mark.parametrize("strategy", [MetricAgg, FedAvg, FedSgd])
def test_nonfinite_metrics_respect_the_skip_budget(strategy):
  agents = [
    _bundled(1.0, {"n_sum": 10.0, "score_avg": 4.0}),
    _bundled(1.0, {"n_sum": 10.0, "score_avg": float("nan")}),
  ]
  with pytest.raises(ValueError, match="max_skipped=0.0"):
    strategy(max_skipped=0.0).aggregate(agents)


def test_fedavg_raises_when_no_agent_bundle_can_pool():
  with pytest.raises(ValueError, match="avg weight"):
    FedAvg().aggregate([
      _bundled(1.0, {"n_sum": 1.0, "loss_avg": 4.0}, weights={"loss_avg": -1.0}),
      _bundled(3.0, {"n_sum": 1.0, "loss_avg": 9.0}, weights={"loss_avg": float("nan")}),
    ])


def test_fedsgd_skips_an_agent_whose_scalar_keys_differ_from_the_majority():
  full = {"n_sum": 10.0, "loss_sum": 1.0}
  with pytest.warns(RuntimeWarning, match="majority"):
    out = FedSgd(_p(0.0)).aggregate([
      _bundled(1.0, dict(full)), _bundled(3.0, dict(full)), _bundled(100.0, {"n_sum": 980.0}),
    ])
  assert float(out.params["w"]) == pytest.approx(2.0)


# --- how much of a round may be skipped before the task fails ---

def test_fedavg_fails_the_round_when_the_skipped_share_is_over_max_skipped():
  agents = [_agent(_p(1.0), 10), _agent(_p(1.0), 10), _agent(None, 10), _agent(None, 10)]
  with pytest.raises(ValueError, match="max_skipped=0.25"):
    FedAvg(max_skipped=0.25).aggregate(agents)


def test_fedavg_averages_a_round_whose_skipped_share_is_within_max_skipped():
  agents = [_agent(_p(1.0), 10), _agent(_p(2.0), 10), _agent(_p(3.0), 10), _agent(None, 10)]
  with pytest.warns(RuntimeWarning, match="no params"):
    out = FedAvg(max_skipped=0.25).aggregate(agents)
  assert float(out.params["w"]) == pytest.approx(2.0)


def test_fedavg_allows_half_a_round_to_be_skipped_by_default():
  agents = [_agent(_p(1.0), 10), _agent(_p(3.0), 10), _agent(None, 10), _agent(None, 10)]
  with pytest.warns(RuntimeWarning, match="no params"):
    out = FedAvg().aggregate(agents)
  assert float(out.params["w"]) == pytest.approx(2.0)


def test_fedavg_fails_a_round_where_more_than_half_is_skipped_by_default():
  agents = [_agent(_p(1.0), 10), _agent(None, 10), _agent(None, 10), _agent(None, 10)]
  with pytest.raises(ValueError, match="3 of 4"):
    FedAvg().aggregate(agents)


def test_fedavg_names_every_skipped_agent_by_its_place_in_the_round():
  # agent 0 goes at the metrics gate and agent 3 at the params gate: both keep their own index
  scalars = {"n_sum": 10.0, "loss_avg": 4.0}
  agents = [
    _bundled(1.0, dict(scalars), weights={"loss_avg": -1.0}),
    _bundled(1.0, dict(scalars), weights={"loss_avg": 1.0}),
    _bundled(3.0, dict(scalars), weights={"loss_avg": 1.0}),
    AgentState(params=None, metrics=MetricsBundle(dict(scalars), {}, None, {"loss_avg": 1.0})),
  ]
  with pytest.warns(RuntimeWarning, match=r"0: .*avg weight.*3: .*no params"):
    out = FedAvg(max_skipped=0.5).aggregate(agents)
  assert float(out.params["w"]) == pytest.approx(2.0)


def test_fedavg_rejects_a_max_skipped_outside_zero_to_one():
  with pytest.raises(ValueError, match="max_skipped"):
    FedAvg(max_skipped=1.5)


def test_fedavg_rejects_a_max_skipped_that_is_not_a_number():
  with pytest.raises(ValueError, match="max_skipped"):
    FedAvg(max_skipped="0.9")


def test_fedavg_with_max_skipped_zero_fails_on_a_single_bad_agent():
  agents = [_agent(_p(1.0), 10), _agent(_p(1.0), 10), _agent(None, 10)]
  with pytest.raises(ValueError, match="max_skipped=0"):
    FedAvg(max_skipped=0.0).aggregate(agents)


def test_fedsgd_takes_max_skipped_too():
  agents = [_agent(_p(1.0), 10), _agent(_p(1.0), 10), _agent(None, 10), _agent(None, 10)]
  with pytest.raises(ValueError, match="max_skipped=0.25"):
    FedSgd(_p(0.0), max_skipped=0.25).aggregate(agents)


# --- an empty params dict is an unusable result, not a schema the round can average ---

def test_fedavg_all_empty_params_round_raises_instead_of_wiping_the_model():
  agents = [_agent({}, 10), _agent({}, 10), _agent({}, 10)]
  with pytest.raises(ValueError, match="empty params dict"):
    FedAvg().aggregate(agents)


@pytest.mark.parametrize("weighted", [True, False])
def test_fedsgd_all_empty_round_raises_whether_or_not_it_weights(weighted):
  agents = [_agent({}, 10), _agent({}, 10), _agent({}, 10)]
  with pytest.raises(ValueError, match="empty params dict"):
    FedSgd(_p(10.0), weighted=weighted).aggregate(agents)


def test_fedavg_one_empty_agent_among_two_good_ones_still_completes_the_round():
  strategy = FedAvg()
  _, inter_state = strategy.prepare(strategy.init())
  agents = [
    _agent({"w": torch.tensor([0.0]), "b": torch.tensor([10.0])}, 10),
    _agent({}, 10),
    _agent({"w": torch.tensor([4.0]), "b": torch.tensor([20.0])}, 30),
  ]
  with pytest.warns(RuntimeWarning, match="empty params dict"):
    final_state = strategy.finalize(strategy.aggregate(agents), inter_state)
  assert sorted(final_state.params) == ["b", "w"]
  assert float(final_state.params["w"]) == pytest.approx(3.0)
  assert float(final_state.params["b"]) == pytest.approx(17.5)


def test_fedavg_majority_empty_round_fails_on_max_skipped_not_on_the_one_good_agent_left():
  agents = [_agent({}, 10), _agent({}, 10), _agent(_p(5.0), 10)]
  with pytest.raises(ValueError, match="max_skipped=0.5"):
    FedAvg(max_skipped=0.5).aggregate(agents)


def test_fedavg_aggregate_result_does_not_depend_on_agent_submission_order():
  a = _agent({"w": torch.tensor([0.0]), "b": torch.tensor([1.0])}, 10)
  b = _agent({"w": torch.tensor([4.0]), "b": torch.tensor([2.0])}, 30)
  c = _agent({"b": torch.tensor([3.0]), "w": torch.tensor([9.0])}, 5)  # reversed keys

  forward = FedAvg().aggregate([a, b, c])
  shuffled = FedAvg().aggregate([c, a, b])

  assert list(forward.params) == list(shuffled.params)
  for key in forward.params:
    assert torch.allclose(forward.params[key], shuffled.params[key])


def test_fedavg_skips_an_agent_whose_reported_rows_dwarf_the_round():
  agents = [_agent(_p(1.0), 1e308), _agent(_p(1.0), 10), _agent(_p(4.0), 30)]
  with pytest.warns(RuntimeWarning, match="far over the round's median"):
    out = FedAvg().aggregate(agents)
  assert float(out.params["w"]) == pytest.approx(3.25)


def test_fedavg_finalize_counts_the_round():
  out = FedAvg().finalize(
    AggrState(params=_p(1.0), metrics=MetricsBundle(scalars={}, histograms={})),
    InterState(round=4),
  )
  assert out.round == 5


# --- FedSgd in isolation ---

def test_fedsgd_on_its_own_starts_with_no_seed_at_all():
  assert FedSgd().init().params is None


def test_fedsgd_init_returns_the_seed_it_was_given():
  seed = _p(7.0)
  assert FedSgd(seed).init().params is seed


def test_fedsgd_prepare_carries_the_weights_past_the_agents():
  strategy = FedSgd(_p(7.0))
  agent_state, inter = strategy.prepare(strategy.init())
  assert agent_state.params is inter.params
  assert float(inter.params["w"]) == 7.0


def test_fedsgd_finalize_steps_the_carried_weights_by_the_averaged_gradient():
  out = FedSgd(_p(0.0), lr=0.5).finalize(
    AggrState(params=_p(4.0), metrics=MetricsBundle(scalars={}, histograms={})),
    InterState(round=0, params=_p(10.0)),
  )
  assert float(out.params["w"]) == pytest.approx(8.0)
  assert out.round == 1


def test_fedsgd_finalize_keeps_a_weight_that_got_no_gradient():
  """A frozen layer sends no gradient, and dropping it would shrink the state every round."""
  out = FedSgd(lr=0.5).finalize(
    AggrState(params=_p(4.0), metrics=MetricsBundle(scalars={}, histograms={})),
    InterState(round=0, params={"w": torch.tensor([10.0]), "frozen": torch.tensor([3.0])}),
  )
  assert sorted(out.params) == ["frozen", "w"]
  assert float(out.params["w"]) == pytest.approx(8.0)
  assert float(out.params["frozen"]) == pytest.approx(3.0)


def test_fedsgd_finalize_names_a_gradient_that_matches_no_weight():
  with pytest.raises(ValueError, match="bias"):
    FedSgd(lr=0.5).finalize(
      AggrState(params=_p(1.0, key="bias"), metrics=MetricsBundle(scalars={}, histograms={})),
      InterState(round=0, params=_p(10.0)),
    )


def test_fedsgd_finalize_without_carried_weights_says_so():
  with pytest.raises(ValueError, match="no weights to step"):
    FedSgd().finalize(
      AggrState(params=_p(4.0), metrics=MetricsBundle(scalars={}, histograms={})),
      InterState(round=0, params=None),
    )


def test_fedsgd_aggregate_averages_the_gradients_equally():
  out = FedSgd(_p(0.0)).aggregate([_agent(_p(0.0)), _agent(_p(4.0))])
  assert float(out.params["w"]) == pytest.approx(2.0)


def test_fedsgd_skips_an_agent_that_sent_no_gradients():
  with pytest.warns(RuntimeWarning, match="no params"):
    out = FedSgd(_p(0.0)).aggregate([_agent(None), _agent(_p(1.0))])
  assert float(out.params["w"]) == pytest.approx(1.0)


def test_fedsgd_drops_a_zero_row_agent_instead_of_averaging_its_gradient_in():
  with pytest.warns(RuntimeWarning, match="no rows"):
    out = FedSgd(_p(0.0)).aggregate([_agent(_p(0.0), 0), _agent(_p(4.0), 9)])
  assert float(out.params["w"]) == pytest.approx(4.0)


def test_fedsgd_raises_when_no_agent_of_the_round_has_rows():
  with pytest.raises(ValueError, match="no agent with rows to average"):
    FedSgd(_p(0.0)).aggregate([_agent(_p(1.0), 0)])


def test_fedsgd_weighted_weights_each_gradient_by_the_rows_behind_it():
  out = FedSgd(_p(0.0), weighted=True).aggregate([_agent(_p(0.0), 1), _agent(_p(4.0), 3)])
  assert float(out.params["w"]) == pytest.approx(3.0)


def test_fedsgd_weighted_names_itself_when_an_agent_reports_no_rows():
  with pytest.raises(ValueError, match="FedSgd"):
    FedSgd(_p(0.0), weighted=True).aggregate([_agent(_p(1.0))])


def test_fedsgd_is_a_fedavg_so_a_subclass_of_either_supplies_every_phase():
  assert issubclass(FedSgd, FedAvg)


# --- MetricAgg in isolation ---

def test_metric_agg_never_carries_parameters_through_any_of_its_four_phases():
  strategy = MetricAgg()
  server = strategy.init()
  agent_state, inter = strategy.prepare(server)
  aggr = strategy.aggregate([_agent(_p(1.0), 10), _agent(_p(3.0), 30)])
  assert server.params is None
  assert agent_state.params is None
  assert aggr.params is None
  assert strategy.finalize(aggr, inter).params is None


def test_metric_agg_prepare_sends_no_parameters_even_when_the_server_state_carries_some():
  # every agent measures the weights the plan baked in, not the ones a state carries
  state = ServerState(params=_p(7.0), round=0, metrics=MetricsBundle(scalars={}, histograms={}))
  agent_state, _ = MetricAgg().prepare(state)
  assert agent_state.params is None


def test_metric_agg_pools_agents_that_reported_no_row_count():
  # FedAvg would skip both for want of an 'n' to weight by
  out = MetricAgg().aggregate([_bundled(1.0, {"acc_avg": 0.4}), _bundled(3.0, {"acc_avg": 0.8})])
  assert out.metrics.scalars["acc"] == pytest.approx(0.6)


def test_metric_agg_pools_an_agent_that_reported_no_rows():
  out = MetricAgg().aggregate([_agent(_p(1.0), 0), _agent(_p(1.0), 10)])
  assert out.metrics.scalars["n"] == pytest.approx(10.0)


def test_metric_agg_pools_a_zero_row_agent_without_calling_it_a_skip():
  # the sum is 10.0 whether zero pools or skips, so only the absence of the warning tells them apart
  with warnings.catch_warnings():
    warnings.simplefilter("error")
    out = MetricAgg().aggregate([_agent(_p(1.0), 0), _agent(_p(1.0), 10)])
  assert out.metrics.scalars["n"] == pytest.approx(10.0)


def test_metric_agg_skips_an_agent_reporting_a_non_finite_n_sum():
  # the round's 'n' is a sum, so one inf would be the only number the measurement reports
  with pytest.warns(RuntimeWarning, match="not finite"):
    out = MetricAgg().aggregate([_agent(_p(1.0), float("inf")), _agent(_p(1.0), 10)])
  assert out.metrics.scalars["n"] == pytest.approx(10.0)


def test_metric_agg_skips_an_agent_reporting_a_negative_n_sum():
  with pytest.warns(RuntimeWarning, match="negative"):
    out = MetricAgg().aggregate([_agent(_p(1.0), -5), _agent(_p(1.0), 10)])
  assert out.metrics.scalars["n"] == pytest.approx(10.0)


@pytest.mark.parametrize("count", [float("nan"), float("inf"), -1.0])
@pytest.mark.parametrize("key", ["n", "n_sum"])
@pytest.mark.parametrize("strategy", [MetricAgg, FedAvg, FedSgd])
def test_strategies_invalid_counts_do_not_outvote_a_valid_metric_schema(count, key, strategy):
  agents = [
    _bundled(100.0, {key: count, "other_avg": 9.0}),
    _bundled(1.0, {key: 10.0, "acc_avg": 0.6}),
    _bundled(100.0, {key: count, "other_avg": 9.0}),
  ]
  with pytest.warns(RuntimeWarning, match=r"0: .*'n'.*2: .*'n'"):
    out = strategy(max_skipped=2 / 3).aggregate(agents)
  assert out.metrics.scalars["acc"] == pytest.approx(0.6)
  assert "other" not in out.metrics.scalars
  if key == "n_sum":
    assert out.metrics.scalars["n"] == 10.0
  if out.params is not None:
    assert out.params["w"].item() == pytest.approx(1.0)


def test_metric_agg_invalid_counts_do_not_change_which_valid_schema_wins():
  agents = [
    _bundled(1.0, {"n_sum": float("nan"), "other_avg": 9.0}),
    _bundled(1.0, {"n_sum": 10.0, "other_avg": 9.0}),
    _bundled(1.0, {"n_sum": 10.0, "acc_avg": 0.4}),
    _bundled(1.0, {"n_sum": 10.0, "acc_avg": 0.8}),
    _bundled(1.0, {"n_sum": -1.0, "other_avg": 9.0}),
  ]
  with pytest.warns(RuntimeWarning, match="3 of 5") as reported:
    out = MetricAgg(max_skipped=0.6).aggregate(agents)
  assert out.metrics.scalars == {"n": 20.0, "acc": pytest.approx(0.6)}
  message = str(reported[0].message)
  assert '0: "reported an \'n\' that is not finite' in message
  assert "1: 'off the majority metric keys'" in message
  assert '4: "reported a negative \'n\'' in message


def test_metric_agg_invalid_counts_do_not_break_a_tie_between_valid_schemas():
  agents = [
    _bundled(1.0, {"n_sum": 10.0, "acc_avg": 0.6}),
    _bundled(1.0, {"n_sum": 10.0, "other_avg": 9.0}),
    _bundled(1.0, {"n_sum": float("nan"), "other_avg": 9.0}),
  ]
  with pytest.warns(RuntimeWarning, match="not finite"):
    with pytest.raises(ValueError, match="key sets differ"):
      MetricAgg(max_skipped=1.0).aggregate(agents)


def test_metric_agg_invalid_counts_still_count_toward_the_skip_budget():
  agents = [
    _bundled(1.0, {"n_sum": float("nan"), "other_avg": 9.0}),
    _bundled(1.0, {"n_sum": 10.0, "acc_avg": 0.6}),
    _bundled(1.0, {"n_sum": -1.0, "other_avg": 9.0}),
  ]
  with pytest.raises(ValueError, match="max_skipped=0.5"):
    MetricAgg().aggregate(agents)


def test_metric_agg_raises_in_its_own_words_when_every_row_count_is_unusable():
  with pytest.raises(ValueError, match="MetricAgg has no agent metrics it can pool"):
    MetricAgg().aggregate([_agent(_p(1.0), float("inf")), _agent(_p(1.0), -5)])


def test_metric_agg_pools_an_agent_whose_parameters_are_not_finite():
  # nothing averages the parameters, so a nan among them cannot reach the round's result
  out = MetricAgg().aggregate([_agent(_p(float("nan")), 10), _agent(_p(1.0), 10)])
  assert out.metrics.scalars["n"] == pytest.approx(20.0)
  assert out.params is None


def test_metric_agg_pools_an_agent_that_sent_no_parameters_at_all():
  out = MetricAgg().aggregate([_agent(None, 10), _agent(_p(1.0), 10)])
  assert out.metrics.scalars["n"] == pytest.approx(20.0)


def test_metric_agg_skips_the_agent_whose_avg_weight_cannot_pool():
  with pytest.warns(RuntimeWarning, match="avg weight"):
    out = MetricAgg().aggregate([
      _bundled(1.0, {"acc_avg": 0.9}, weights={"acc_avg": -1.0}),
      _bundled(1.0, {"acc_avg": 0.4}, weights={"acc_avg": 1.0}),
      _bundled(1.0, {"acc_avg": 0.8}, weights={"acc_avg": 1.0}),
    ])
  assert out.metrics.scalars["acc"] == pytest.approx(0.6)


def test_metric_agg_raises_when_no_agent_reported_a_bundle_it_can_pool():
  with pytest.raises(ValueError, match="MetricAgg has no agent metrics it can pool"):
    MetricAgg().aggregate([
      _bundled(1.0, {"acc_avg": 0.4}, weights={"acc_avg": float("nan")}),
      _bundled(3.0, {"acc_avg": 0.8}, weights={"acc_avg": float("inf")}),
    ])


def test_metric_agg_aggregate_on_an_empty_agent_list_raises_value_error_not_index_error():
  with pytest.raises(ValueError, match="of the 0 agents"):
    MetricAgg().aggregate([])


def test_metric_agg_pools_a_round_whose_skipped_share_is_within_max_skipped():
  with pytest.warns(RuntimeWarning, match="majority"):
    out = MetricAgg(max_skipped=0.25).aggregate([
      _bundled(1.0, {"acc_avg": 0.4}), _bundled(1.0, {"acc_avg": 0.6}),
      _bundled(1.0, {"acc_avg": 0.8}), _bundled(1.0, {"other_avg": 9.0}),
    ])
  assert out.metrics.scalars["acc"] == pytest.approx(0.6)


def test_metric_agg_fails_the_round_when_the_skipped_share_is_over_max_skipped():
  with pytest.raises(ValueError, match="max_skipped=0.25"):
    MetricAgg(max_skipped=0.25).aggregate([
      _bundled(1.0, {"acc_avg": 0.4}), _bundled(1.0, {"acc_avg": 0.6}),
      _bundled(1.0, {"a_avg": 1.0}), _bundled(1.0, {"b_avg": 2.0}),
    ])


def test_metric_agg_with_max_skipped_zero_fails_on_a_single_bad_agent():
  with pytest.raises(ValueError, match="max_skipped=0"):
    MetricAgg(max_skipped=0.0).aggregate([
      _bundled(1.0, {"acc_avg": 0.4}), _bundled(1.0, {"acc_avg": 0.6}),
      _bundled(1.0, {"other_avg": 9.0}),
    ])


def test_metric_agg_rejects_a_max_skipped_outside_zero_to_one():
  with pytest.raises(ValueError, match="max_skipped"):
    MetricAgg(max_skipped=1.5)


@pytest.mark.parametrize("strategy", [FedAvg, MetricAgg])
def test_a_numpy_float_is_a_number_for_max_skipped(strategy):
  # np.float32 is not a float subclass, so an isinstance((int, float)) check would refuse it
  assert strategy(max_skipped=numpy.float32(0.5)).max_skipped == pytest.approx(0.5)
  assert strategy(max_skipped=numpy.float64(0.25)).max_skipped == pytest.approx(0.25)


@pytest.mark.parametrize("strategy", [FedAvg, MetricAgg])
def test_a_bool_is_not_a_share_of_a_round(strategy):
  # True is a Real in range, so it would otherwise pass as "skip the whole round"
  with pytest.raises(ValueError, match="max_skipped"):
    strategy(max_skipped=True)
  with pytest.raises(ValueError, match="max_skipped"):
    strategy(max_skipped=False)


def test_metric_agg_rejects_a_max_skipped_that_is_not_a_number():
  with pytest.raises(ValueError, match="max_skipped"):
    MetricAgg(max_skipped="0.9")


def test_metric_agg_runs_no_optimizer_and_one_local_epoch():
  assert MetricAgg().optimizer is None
  assert MetricAgg().local_epochs == 1


def test_metric_agg_finalize_counts_the_round():
  out = MetricAgg().finalize(
    AggrState(params=None, metrics=MetricsBundle(scalars={}, histograms={})),
    InterState(round=4),
  )
  assert out.round == 5


def test_metric_agg_finalize_carries_the_pooled_metrics_into_the_server_state():
  bundle = MetricsBundle(scalars={"acc": 0.5}, histograms={})
  out = MetricAgg().finalize(AggrState(params=None, metrics=bundle), InterState(round=0))
  assert out.metrics is bundle


def test_metric_agg_is_not_a_fedavg_so_it_inherits_none_of_the_averaging():
  assert not issubclass(MetricAgg, FedAvg)


# --- the Strategy shape ---

def test_metric_agg_matches_the_strategy_shape():
  assert isinstance(MetricAgg(), Strategy)


def test_the_shipped_strategies_match_the_strategy_shape():
  assert isinstance(FedAvg(), Strategy)
  assert isinstance(FedSgd(), Strategy)


def test_four_methods_are_a_strategy_without_inheriting_anything():
  class Mine:
    def init(self): ...
    def prepare(self, server_state): ...
    def aggregate(self, agent_states): ...
    def finalize(self, aggr_state, inter_state): ...

  assert isinstance(Mine(), Strategy)


def test_a_missing_phase_is_not_a_strategy():
  class Missing:
    def init(self): ...
    def prepare(self, server_state): ...
    def aggregate(self, agent_states): ...

  assert not isinstance(Missing(), Strategy)


# --- a net that arrives already traced ---

class OffTheShelf(nn.Module):
  """The shape torch.jit.script cannot take: **kwargs, an optional argument, tuple output."""

  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(2, 3)

  def forward(self, petal_length, petal_width=None, **kwargs):
    left = petal_length.reshape([petal_length.size(0), 1]).float()
    right = petal_width.reshape([petal_width.size(0), 1]).float()
    return (self.fc(torch.cat([left, right], dim=1)),)


def _traced(net, columns=2, rows=4):
  example = tuple(torch.ones(rows, 1) for _ in range(columns))
  return torch.jit.trace(net, example)


def test_an_off_the_shelf_net_cannot_be_scripted_but_can_be_traced():
  with pytest.raises(Exception, match="variable number of arguments"):
    torch.jit.script(OffTheShelf())
  assert isinstance(_traced(OffTheShelf()), torch.jit.ScriptModule)


def test_a_traced_net_reads_its_column_names_off_its_schema():
  plan = _with_net(_traced(OffTheShelf()), source=Iris)
  assert _args(plan, 2) == ["petal_length", "petal_width"]


def test_a_traced_net_keeps_its_own_class_name():
  assert _with_net(_traced(OffTheShelf()), source=Iris).model.__name__ == "OffTheShelf"


def test_a_traced_net_returning_a_dict_says_how_to_make_it_a_tuple():
  class Keyed(nn.Module):
    def forward(self, petal_length, petal_width):
      return {"logits": petal_length}

  traced = torch.jit.trace(Keyed(), (torch.ones(4, 1), torch.ones(4, 1)), strict=False)
  with pytest.raises(ValueError, match="return_dict=False"):
    _with_net(traced, source=Iris)


def test_a_traced_net_binds_every_column_its_schema_names():
  class Wide(nn.Module):
    def forward(self, a, b, c, d, e, f, g, h):
      return a

  columns = [f"c{i}" for i in range(8)]
  traced = torch.jit.trace(Wide(), tuple(torch.ones(4, 1) for _ in columns))
  # a source() of its own, so the parameter names are the column names
  def eight(data: Iris) -> Dict[str, torch.Tensor]:
    out = {name: data.sepal_length.tensor() for name in "abcdefgh"}
    out["species"] = data.species.tensor()
    return out

  plan = build_train(net=traced, source=eight, target="species", loss=Loss.cross_entropy)
  assert _args(plan, 8) == list("abcdefgh")
