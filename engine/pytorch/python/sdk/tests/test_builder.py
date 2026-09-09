"""build_train: assembly, dataset resolution, validation errors, and the strategies alone."""

import os
import sys
from typing import Dict, Final, List

import pytest
import torch
import torch.nn as nn
import torch.nn.functional as F

import ifed
from ifed import (
  AggrState, AgentState, Dataset, EvalContext, EvalStage, Evaluate, FedAvg, FedSgd, Float,
  Flow, Integer, InterState, Loss, Metrics, MetricsBundle, MulticlassMetrics, Optimizer,
  Scores, ServerState, Strategy, String, aggregate_metrics, build_train,
)
from ifed.config import _federated_configs
from ifed.tokenizer import Tokenizer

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
    kwargs.setdefault("metrics", Metrics().register_avg("acc"))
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
  assert annotations["epochs"] == Final[int]


def test_rows_and_loss_sum_buffers_are_registered():
  instance = _floor().model()
  buffers = dict(instance.named_buffers())
  assert set(buffers) == {"rows", "loss_sum"}
  assert buffers["rows"].shape == (1,)
  assert buffers["loss_sum"].shape == (1,)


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


def test_source_taking_self_raises():
  def method(self, data: Iris) -> Dict[str, torch.Tensor]:
    return data.tensors()

  with pytest.raises(ValueError, match="takes no self"):
    build_train(net=MyNet(), source=method, loss=Loss.cross_entropy, target="species")


def test_source_annotating_four_datasets_raises():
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

  with pytest.raises(ValueError, match="annotates 4 datasets and joins at most 3"):
    build_train(net=MyNet(), source=four, loss=Loss.cross_entropy, target="a")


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


def test_a_lone_parameter_is_the_cat_when_a_source_of_your_own_names_the_columns():
  # the keys a written source() returns are unknowable, so a lone name cannot be trusted
  def rename(data: Iris) -> Dict[str, torch.Tensor]:
    out = data.tensors()
    return {"sepal_length": out["sepal_length"], "species": out["species"]}

  class Named(nn.Module):
    def forward(self, sepal_length: torch.Tensor) -> torch.Tensor:
      return sepal_length

  plan = build_train(net=Named(), source=rename, target="species", loss=Loss.cross_entropy,
                     features=["sepal_length"])
  assert plan.model().features == ["sepal_length"]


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


def _args(plan, count):
  model = plan.model()
  return [getattr(model, f"arg{i}") for i in range(count)]


def test_a_multi_parameter_net_reads_the_columns_its_parameters_name():
  plan = _with_net(TwoColumnNet(), source=Iris)
  assert _args(plan, 2) == ["petal_length", "petal_width"]


def test_a_single_parameter_net_still_gets_the_cat_d_tensor():
  # unchanged: one parameter is the old contract, whatever it is called
  plan = _with_net(MyNet())
  assert plan.model().features == ["sepal_length", "sepal_width", "petal_length", "petal_width"]
  assert not hasattr(plan.model(), "arg0")


def test_a_name_bound_net_refuses_features():
  with pytest.raises(ValueError, match="Nothing would read features="):
    _with_net(TwoColumnNet(), features=["petal_length"])


def test_a_parameter_naming_no_column_raises():
  class Wrong(nn.Module):
    def forward(self, petal_length: torch.Tensor, nope: torch.Tensor) -> torch.Tensor:
      return petal_length

  with pytest.raises(ValueError, match="'nope' matches none of"):
    _with_net(Wrong(), source=Iris)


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


def test_more_parameters_than_the_builder_writes_calls_for_raises():
  class Nine(nn.Module):
    def forward(self, a, b, c, d, e, f, g, h, i) -> torch.Tensor:
      return a

  with pytest.raises(ValueError, match="fills at most 8 by name"):
    _with_net(Nine())


def test_a_source_of_your_own_has_its_column_names_taken_on_trust():
  # the keys a written source() returns are not knowable here, so the names are not checked
  def rename(data: Iris) -> Dict[str, torch.Tensor]:
    out = data.tensors()
    return {"whatever": out["petal_length"], "other": out["petal_width"],
            "species": out["species"]}

  plan = build_train(net=TwoColumnNet(), source=rename, target="species",
                     loss=Loss.cross_entropy)
  assert _args(plan, 2) == ["petal_length", "petal_width"]


# --- tokenizer= ---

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


def text_source(data: Reviews, tok: ifed.Tokenizer) -> Dict[str, torch.Tensor]:
  input_ids, attention_mask = data.text.tokenize(tok)
  return {
    "input_ids": input_ids, "attention_mask": attention_mask, "label": data.label.tensor(),
  }


def bare_annotated_source(data: Reviews, tok: Tokenizer) -> Dict[str, torch.Tensor]:
  input_ids, attention_mask = data.text.tokenize(tok)
  return {
    "input_ids": input_ids, "attention_mask": attention_mask, "label": data.label.tensor(),
  }


def _tok(max_len: int = 8):
  return ifed.Tokenizer.from_file(_TOK_JSON, max_len)


def _text_plan(**kwargs):
  real = _tok()
  kwargs.setdefault("net", TextNet(real.vocab_size(), real.pad_id()))
  kwargs.setdefault("source", text_source)
  kwargs.setdefault("tokenizer", real)
  kwargs.setdefault("target", "label")
  kwargs.setdefault("loss", Loss.cross_entropy)
  return build_train(**kwargs)


def test_the_tokenizer_reaches_the_model_so_the_compile_bakes_it_in():
  tok = _tok()
  model = _text_plan(tokenizer=tok).model()
  assert model.tok is tok
  assert model.has_tok is True
  assert model.__class__.__annotations__["has_tok"] == Final[bool]


def test_a_plan_without_a_tokenizer_has_none_of_it():
  model = _floor().model()
  assert model.has_tok is False
  assert not hasattr(model, "tok")


def test_the_source_compiles_against_the_native_tokenizer_class():
  # 'ifed.Tokenizer' is a plain Python class, and TorchScript needs the native one in its place
  installed = _text_plan().model.source.__globals__["_IFED_USER_SOURCE"]
  assert installed is not text_source
  assert isinstance(installed.__globals__["Tokenizer"], torch.ScriptClass)
  assert isinstance(installed.__globals__["ifed"].Tokenizer, torch.ScriptClass)


def test_the_shim_still_answers_for_the_rest_of_the_module():
  shim = _text_plan().model.source.__globals__["_IFED_USER_SOURCE"].__globals__["ifed"]
  assert shim.Dataset is ifed.Dataset


def test_a_bare_tokenizer_annotation_is_read_the_same_way():
  plan = _text_plan(source=bare_annotated_source)
  assert plan.model().has_tok is True


def test_a_source_asking_for_a_tokenizer_needs_one_passed():
  tok = _tok()
  with pytest.raises(ValueError, match="no tokenizer="):
    build_train(
      net=TextNet(tok.vocab_size(), tok.pad_id()), source=text_source, target="label",
      loss=Loss.cross_entropy,
    )


def test_a_tokenizer_needs_a_source_that_asks_for_it():
  with pytest.raises(ValueError, match="only reachable through source"):
    _text_plan(source=source, target="species", net=MyNet())


def test_the_tokenizer_parameter_comes_last():
  def tok_first(tok: ifed.Tokenizer, data: Reviews) -> Dict[str, torch.Tensor]:
    return {"label": data.label.tensor()}

  with pytest.raises(ValueError, match=r"hands source\(\) the tokenizer last"):
    _text_plan(source=tok_first)


def test_a_dataset_class_source_tokenizes_every_string_field():
  # source=Reviews needs no source() at all: each String() field becomes ids plus a mask
  plan = _text_plan(source=Reviews, net=TextNet(_tok().vocab_size()))
  assert plan.model().emb == ["text"]
  assert "_IFED_USER_SOURCE" not in plan.model.source.__globals__


# --- features_emb= ---

class Notes(Dataset):
  title = String()
  body = String()
  label = Integer()


class BodyNet(nn.Module):
  """Names one field's columns in full, so two tokenized fields stay unambiguous."""

  def __init__(self):
    super().__init__()
    self.emb_layer = nn.Embedding(30, 4)
    self.fc = nn.Linear(4, 2)

  def forward(self, body_input_ids: torch.Tensor,
              body_attention_mask: torch.Tensor) -> torch.Tensor:
    mask = body_attention_mask.unsqueeze(-1).float()
    return self.fc((self.emb_layer(body_input_ids) * mask).sum(dim=1))


class TitleNet(BodyNet):
  def forward(self, title_input_ids: torch.Tensor,
              title_attention_mask: torch.Tensor) -> torch.Tensor:
    mask = title_attention_mask.unsqueeze(-1).float()
    return self.fc((self.emb_layer(title_input_ids) * mask).sum(dim=1))


class BIdsNet(BodyNet):
  """Reads the columns a dict features_emb= renamed, one name given and the mask following it."""

  def forward(self, b_input_ids: torch.Tensor,
              b_attention_mask: torch.Tensor) -> torch.Tensor:
    mask = b_attention_mask.unsqueeze(-1).float()
    return self.fc((self.emb_layer(b_input_ids) * mask).sum(dim=1))


class BShortNet(BodyNet):
  """Reads the two names a dict features_emb= gave outright."""

  def forward(self, b_ids: torch.Tensor, b_mask: torch.Tensor) -> torch.Tensor:
    return self.fc((self.emb_layer(b_ids) * b_mask.unsqueeze(-1).float()).sum(dim=1))


def _notes_plan(**kwargs):
  kwargs.setdefault("net", BodyNet())
  kwargs.setdefault("source", Notes)
  return _text_plan(**kwargs)


def test_features_emb_picks_one_field_out_of_several():
  assert _notes_plan(features_emb=["body"]).model().emb == ["body"]


def test_features_emb_keeps_the_order_it_was_given():
  assert _notes_plan(features_emb=["body", "title"]).model().emb == ["body", "title"]


def test_features_emb_takes_a_tuple_too():
  assert _notes_plan(features_emb=("body",)).model().emb == ["body"]


def test_without_features_emb_every_string_field_is_tokenized():
  assert _notes_plan().model().emb == ["title", "body"]


def test_features_emb_binds_the_columns_of_the_field_it_names():
  plan = _notes_plan(features_emb=["body"])
  assert _args(plan, 2) == ["body_input_ids", "body_attention_mask"]


def test_a_field_features_emb_leaves_out_produces_no_columns():
  # 'title' is not tokenized, so the parameter naming its ids matches nothing
  with pytest.raises(ValueError, match="title_input_ids"):
    _notes_plan(features_emb=["body"], net=TitleNet())


def test_two_tokenized_fields_make_a_plain_parameter_ambiguous():
  class Plain(BodyNet):
    def forward(self, input_ids: torch.Tensor, attention_mask: torch.Tensor) -> torch.Tensor:
      return self.fc(self.emb_layer(input_ids).sum(dim=1))

  with pytest.raises(ValueError, match=r"features_emb=\['body'\]"):
    _notes_plan(net=Plain())


def test_features_emb_is_what_lets_an_off_the_shelf_net_bind_by_suffix():
  class Plain(BodyNet):
    def forward(self, input_ids: torch.Tensor, attention_mask: torch.Tensor) -> torch.Tensor:
      return self.fc(self.emb_layer(input_ids).sum(dim=1))

  plan = _notes_plan(net=Plain(), features_emb=["body"])
  assert _args(plan, 2) == ["body_input_ids", "body_attention_mask"]


def test_one_parameter_naming_a_column_reads_that_column():
  class IdsOnly(BodyNet):
    def forward(self, body_input_ids: torch.Tensor) -> torch.Tensor:
      return self.fc(self.emb_layer(body_input_ids).sum(dim=1))

  plan = _notes_plan(net=IdsOnly(), features_emb=["body"])
  assert _args(plan, 1) == ["body_input_ids"]
  assert plan.model().features == []


def test_a_model_that_skips_the_mask_binds_what_it_does_name():
  # 'token_type_ids' matches no column and is defaulted, so it is left at its default
  class NoMask(BodyNet):
    def forward(self, input_ids: torch.Tensor,
                token_type_ids: torch.Tensor = None) -> torch.Tensor:
      return self.fc(self.emb_layer(input_ids).sum(dim=1))

  plan = _notes_plan(net=NoMask(), features_emb=["body"])
  assert _args(plan, 1) == ["body_input_ids"]


class PlainNet(BodyNet):
  """Off the shelf: its parameters are the plain column names, with no field prefix."""

  def forward(self, input_ids: torch.Tensor, attention_mask: torch.Tensor) -> torch.Tensor:
    mask = attention_mask.unsqueeze(-1).float()
    return self.fc((self.emb_layer(input_ids) * mask).sum(dim=1))


def test_a_dict_names_the_columns_a_field_becomes():
  plan = _notes_plan(net=PlainNet(),
                     features_emb={"body": ("input_ids", "attention_mask")})
  assert plan.model().emb == ["body"]
  assert _args(plan, 2) == ["input_ids", "attention_mask"]


def test_a_dict_entry_of_one_name_raises():
  with pytest.raises(TypeError, match=r"\('b_input_ids', 'attention_mask'\)"):
    _notes_plan(net=BIdsNet(), features_emb={"body": "b_input_ids"})


def test_the_two_names_in_a_dict_are_taken_as_they_are():
  model = _notes_plan(net=BShortNet(), features_emb={"body": ("b_ids", "b_mask")}).model()
  assert model.emb_ids == ["b_ids"]
  assert model.emb_mask == ["b_mask"]


def test_a_dict_keeps_the_order_it_was_given():
  plan = _notes_plan(net=BShortNet(), features_emb={"body": ("b_ids", "b_mask"),
                                                   "title": ("t_ids", "t_mask")})
  assert plan.model().emb == ["body", "title"]
  assert plan.model().emb_ids == ["b_ids", "t_ids"]


def test_a_dict_lets_a_stock_net_bind_with_both_fields_tokenized():
  # the list form cannot: two '<field>_input_ids' make a plain 'input_ids' ambiguous
  plan = _notes_plan(net=PlainNet(),
                     features_emb={"body": ("input_ids", "attention_mask"),
                                   "title": ("t_ids", "t_mask")})
  assert plan.model().emb == ["body", "title"]
  assert _args(plan, 2) == ["input_ids", "attention_mask"]


def test_the_ambiguous_parameter_message_names_the_dict_form():
  with pytest.raises(ValueError, match=r"features_emb=\{'body': \('input_ids', '<mask>'\)\}"):
    _notes_plan(net=PlainNet())


def test_a_dict_naming_an_unknown_field_raises():
  with pytest.raises(ValueError, match=r"names \['nope'\], which"):
    _notes_plan(features_emb={"nope": ("input_ids", "attention_mask")})


def test_a_dict_naming_a_numeric_field_raises():
  with pytest.raises(ValueError, match="declares as numeric fields"):
    _notes_plan(features_emb={"label": ("input_ids", "attention_mask")})


def test_an_empty_dict_raises():
  with pytest.raises(ValueError, match=r"features_emb=\{\}\) names no field"):
    _notes_plan(features_emb={})


def test_a_dict_entry_of_three_names_raises():
  with pytest.raises(TypeError, match="the two column names it becomes"):
    _notes_plan(features_emb={"body": ("a_ids", "a_mask", "a_extra")})


def test_a_dict_entry_that_names_nothing_raises():
  with pytest.raises(TypeError, match=r"gives 'body' 3"):
    _notes_plan(features_emb={"body": 3})


def test_a_column_named_after_a_field_of_the_dataset_raises():
  with pytest.raises(ValueError, match=r"would write \['label'\]"):
    _notes_plan(features_emb={"body": ("label", "b_mask")})


def test_two_fields_given_the_same_column_raises():
  with pytest.raises(ValueError, match=r"gives \['input_ids'\]"):
    _notes_plan(features_emb={"body": ("input_ids", "b_mask"),
                              "title": ("input_ids", "t_mask")})


def test_a_column_forward_cannot_take_as_a_parameter_raises():
  with pytest.raises(ValueError, match="cannot take as parameter names"):
    _notes_plan(features_emb={"body": ("b ids", "b-mask")})


def test_a_dict_without_a_tokenizer_raises():
  with pytest.raises(ValueError, match="needs a tokenizer"):
    build_train(net=PlainNet(), source=Notes, target="label", loss=Loss.cross_entropy,
                features_emb={"body": ("input_ids", "attention_mask")})


def test_a_dict_with_a_source_of_your_own_raises():
  with pytest.raises(ValueError, match="source= is a function of your own"):
    _text_plan(features_emb={"text": ("input_ids", "attention_mask")})


def test_features_emb_naming_an_unknown_field_raises():
  with pytest.raises(ValueError, match=r"names \['nope'\], which"):
    _notes_plan(features_emb=["nope"])


def test_features_emb_naming_a_numeric_field_raises():
  with pytest.raises(ValueError, match="declares as numeric fields"):
    _notes_plan(features_emb=["label"])


def test_features_emb_repeating_a_field_raises():
  with pytest.raises(ValueError, match="more than once"):
    _notes_plan(features_emb=["body", "body"])


def test_an_empty_features_emb_raises():
  with pytest.raises(ValueError, match="names no field"):
    _notes_plan(features_emb=[])


def test_features_emb_as_a_bare_string_raises():
  with pytest.raises(TypeError, match=r"takes a list of String\(\) field names"):
    _notes_plan(features_emb="body")


def test_features_emb_with_a_source_of_your_own_raises():
  with pytest.raises(ValueError, match="source= is a function of your own"):
    _text_plan(features_emb=["text"])


def test_features_emb_without_a_tokenizer_raises():
  with pytest.raises(ValueError, match="needs a tokenizer"):
    build_train(net=BodyNet(), source=Notes, target="label", loss=Loss.cross_entropy,
                features_emb=["body"])


def test_a_dataset_class_source_needs_a_string_field_to_tokenize():
  with pytest.raises(ValueError, match="declares none"):
    _text_plan(source=Iris, target="species", net=MyNet())


def test_an_auto_tokenized_class_source_needs_a_net_that_reads_the_columns():
  with pytest.raises(ValueError, match="Name it after a column"):
    _text_plan(source=Reviews, net=nn.Linear(4, 2))


def test_a_standard_signature_finds_the_tokenized_columns_by_suffix():
  # 'input_ids' is the HF parameter name; the free source() prefixes it with the field
  plan = _text_plan(source=Reviews, net=TextNet(_tok().vocab_size()))
  assert _args(plan, 2) == ["text_input_ids", "text_attention_mask"]


def test_an_ambiguous_suffix_match_raises():
  class TwoTexts(Dataset):
    review = String()
    summary = String()
    label = Integer()

  with pytest.raises(ValueError, match=r"nor exactly one '<field>_input_ids'"):
    _text_plan(source=TwoTexts, net=TextNet(_tok().vocab_size()))


def test_tokenizer_takes_what_from_file_returns():
  with pytest.raises(TypeError, match="ifed.Tokenizer.from_file"):
    _text_plan(tokenizer="tokenizer.json")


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
  without = _floor(evaluate=accuracy, metrics=Metrics().register_avg("acc")).model
  assert "update" in with_update._track.__code__.co_names
  assert "update" not in without._track.__code__.co_names


# --- how a score reduces ---

def test_an_unregistered_score_raises_instead_of_guessing():
  m = Metrics()
  ctx = EvalContext(4, -1, False, False, True)
  with pytest.raises(ValueError, match="not registered"):
    m.track("acc", 1.0, ctx, 3.0)


def test_register_avg_makes_the_score_a_row_weighted_average():
  m = Metrics().register_avg("acc")
  ctx = EvalContext(4, -1, False, False, True)
  m.track("acc", 1.0, ctx, 3.0)
  m.track("acc", 0.0, ctx, 1.0)
  assert m.collect().scalars["after_train_acc_avg"] == pytest.approx(0.75)


def test_one_register_call_takes_several_names():
  m = Metrics().register_sum("hits", "misses")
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
  plan = _floor(evaluate=accuracy, metrics=Metrics().register_histogram("classes"))
  assert plan.model is not None


def test_registering_no_name_raises():
  with pytest.raises(ValueError, match="at least one"):
    Metrics().register_avg()


def test_register_sum_adds_the_score_up_instead():
  m = Metrics().register_sum("errors")
  ctx = EvalContext(4, -1, False, False, True)
  m.track("errors", 2.0, ctx, 10.0)
  m.track("errors", 3.0, ctx, 10.0)
  assert m.collect().scalars["after_train_errors_sum"] == 5.0


def test_register_min_and_max_keep_the_edges():
  m = Metrics().register_min("low").register_max("high")
  ctx = EvalContext(4, -1, False, False, True)
  for value in (0.5, 0.1, 0.9):
    m.track("low", value, ctx)
    m.track("high", value, ctx)
  scalars = m.collect().scalars
  assert scalars["after_train_low_min"] == 0.1
  assert scalars["after_train_high_max"] == 0.9


def test_an_unweighted_average_ignores_the_row_count():
  m = Metrics().register_avg("balance", weighted=False)
  ctx = EvalContext(4, -1, False, False, True)
  m.track("balance", 1.0, ctx, 99.0)
  m.track("balance", 0.0, ctx, 1.0)
  bundle = m.collect()
  assert bundle.scalars["after_train_balance_avg"] == pytest.approx(0.5)
  assert bundle.avg_weights["after_train_balance_avg"] == 2.0


def test_an_unweighted_score_gives_every_agent_one_vote():
  big = Metrics().register_avg("balance", weighted=False)
  small = Metrics().register_avg("balance", weighted=False)
  ctx = EvalContext(4, -1, False, False, True)
  big.track("balance", 1.0, ctx, 1000.0)
  small.track("balance", 0.0, ctx, 1.0)
  merged, _ = aggregate_metrics([big.collect(), small.collect()])
  assert merged.scalars["after_train_balance"] == pytest.approx(0.5)


def test_the_same_name_cannot_reduce_two_ways():
  m = Metrics().register_sum("errors")
  with pytest.raises(ValueError, match="already registered"):
    m.register_max("errors")


def test_registering_a_name_the_accumulator_owns_raises():
  with pytest.raises(ValueError, match="reserved"):
    MulticlassMetrics(3).register_sum("correct")


def test_registering_a_stage_prefixed_name_raises():
  with pytest.raises(ValueError, match="stage prefix"):
    Metrics().register_sum("after_train_errors")


def test_registering_the_same_reduction_twice_is_fine():
  m = Metrics().register_sum("errors").register_sum("errors")
  assert m is not None


# --- histograms ---

def test_a_registered_histogram_takes_a_count_vector():
  m = Metrics().register_histogram("scores", edges=[0.0, 0.5, 1.0])
  ctx = EvalContext(4, -1, False, False, True)
  m.track("scores", [1.0, 2.0], ctx)
  m.track("scores", [3.0, 0.0], ctx)
  bundle = m.collect()
  assert bundle.histograms["after_train_scores"] == [4.0, 2.0]
  assert bundle.histogram_edges["after_train_scores"] == [0.0, 0.5, 1.0]


def test_an_unregistered_histogram_raises():
  m = Metrics()
  with pytest.raises(ValueError, match="register_histogram"):
    m.track("scores", [1.0], EvalContext(4, -1, False, False, True))


def test_a_histogram_cannot_be_returned_as_a_number():
  m = Metrics().register_histogram("scores")
  ctx = EvalContext(4, -1, False, False, True)
  with pytest.raises(ValueError, match="registered as a histogram"):
    m.track("scores", 1.0, ctx)


def test_a_scalar_cannot_be_returned_as_a_list():
  m = Metrics().register_avg("acc")
  ctx = EvalContext(4, -1, False, False, True)
  with pytest.raises(ValueError, match="not a list"):
    m.track("acc", [1.0], ctx)


def test_a_registered_scalar_takes_an_int_as_an_ordinary_score():
  m = Metrics().register_sum("hits")
  ctx = EvalContext(4, -1, False, False, True)
  m.track("hits", 3, ctx)
  assert m.collect().scalars["after_train_hits_sum"] == 3.0


def test_an_int_score_still_cannot_fill_a_histogram():
  m = Metrics().register_histogram("scores")
  ctx = EvalContext(4, -1, False, False, True)
  with pytest.raises(ValueError, match="registered as a histogram"):
    m.track("scores", 3, ctx)


def test_histograms_from_two_agents_add_up_bin_by_bin():
  ctx = EvalContext(4, -1, False, False, True)
  bundles = []
  for counts in ([1.0, 2.0], [10.0, 20.0]):
    m = Metrics().register_histogram("scores")
    m.track("scores", counts, ctx)
    bundles.append(m.collect())
  merged, _ = aggregate_metrics(bundles)
  assert merged.histograms["after_train_scores"] == [11.0, 22.0]


def test_rows_are_permuted_only_when_a_holdout_is_drawn_from_them():
  from ifed.builder.hooks import _asis, _permute
  assert _floor().model.source.__globals__["_IFED_PERMUTE"] is _asis
  plan = _floor(evaluate=accuracy, metrics=Metrics().register_avg("acc"))
  assert plan.model.source.__globals__["_IFED_PERMUTE"] is _permute


def test_an_evaluate_may_return_a_histogram_in_the_dict():
  def spread(output: torch.Tensor, target: torch.Tensor) -> Scores:
    return {"acc": 1.0, "scores": [float(output.sum().item())]}

  metrics = Metrics().register_avg("acc").register_histogram("scores")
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


def test_export_is_read_off_the_strategy():
  def write(state, out_dir):
    ...

  strategy = FedAvg()
  strategy.export = write
  assert _floor(strategy=strategy).export is write


def test_export_must_be_callable():
  strategy = FedAvg()
  strategy.export = 42
  with pytest.raises(TypeError, match="strategy.export"):
    _floor(strategy=strategy)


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
  with pytest.raises(ValueError, match="no agent with rows to average"):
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


# --- the Strategy shape ---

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


def test_a_traced_net_binds_up_to_the_cap():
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
