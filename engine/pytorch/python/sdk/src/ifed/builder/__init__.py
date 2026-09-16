"""``build_train``: a plain ``nn.Module`` plus a ``source()`` becomes a training ``Plan``.

The net, the loss and the metrics are ordinary objects the caller owns, and the four server
phases live on an ordinary strategy object, so the builder assembles a ``FederatedModel`` and
a ``Plan`` without being able to hide any slot from the caller. This file is the assembly and
its validation only: the model methods it installs are in ``hooks``, the strategy it defaults
to is in ``strategies``, and the states they pass around are in ``states``.
"""

import collections
import copy
import inspect
import itertools
import os
import sys
import types
from typing import (
  Any, Callable, Dict, Final, List, Optional, Tuple, Type, TypeVar, Union, get_args, get_origin,
  get_type_hints,
)

import torch

from ifed.config import (
  EvalStage, FederatedModel, Flow, Optimizer, TrainEvaluate, _OptimizerBase,
  _validate_flow,
)
from ifed.builder.hooks import (
  _NAMED_FORWARDS, _NAMED_FORWARDS_FIRST, _SOURCE_TEMPLATES, _asis, _permute, _template_dump, _template_eval,
  _template_forward, _template_forward_first,
  _template_load, _template_loss, _template_track,
  _template_track_update,
)
from ifed.builder import local as _local
from ifed.metrics import Metrics
from ifed.builder.strategies import FedAvg, Strategy
from ifed.task import Plan
from ifed.tokenizer import Tokenizer, _is_tokenizer, _native
from ifed.types import Dataset

# the net is a submodule, so dump_params() sees `net.fc1.weight`; the wire carries `fc1.weight`
_SOURCE_SHAPE = "def source(data: MyDataset) -> Rows"
_TOKENIZER_SHAPE = "def source(data: MyDataset, tok: ifed.Tokenizer) -> Rows"
_LOSS_SHAPE = "def loss(output: Output, target: Target) -> LossValue"
_EVALUATE_SHAPE = "def evaluate(output: Output, target: Target) -> Scores"
# what evaluate() may ask for past output and target
_EVALUATE_EXTRAS: Final = ("data",)

_PREFIX = "net."

# what the two columns a tokenized field becomes are called by default
_IDS = "input_ids"
_MASK = "attention_mask"

# absent, as opposed to a strategy that deliberately sets the slot to None
_UNSET = object()

# the four server phases: call shape and how many arguments each is called with
_PHASES = {
  "init": ("init() -> ServerState", 0),
  "prepare": ("prepare(server_state) -> (AgentState, inter_state)", 1),
  "aggregate": ("aggregate(agent_states) -> AggrState", 1),
  "finalize": ("finalize(aggr_state, inter_state) -> ServerState", 2),
}

# next() is atomic in CPython, so concurrent builds cannot collide on a module name
_builds = itertools.count(1)

# the shapes build_train accepts, spelled out so the signature says what to write

# one batch of rows, a tensor per column: 'return data.tensors()'
Rows = Dict[str, torch.Tensor]

# what one evaluate() call measured: 'return {"acc": correct / rows}'. A list of numbers is
# a histogram: bin counts added up element-wise across agents.
Scores = Dict[str, Union[float, List[float]]]

# what forward() returned for the batch
Output = torch.Tensor

# the target column for the batch, as source() produced it
Target = torch.Tensor

# the one number loss() returns, still attached to the graph
LossValue = torch.Tensor

D1 = TypeVar("D1", bound=Dataset, contravariant=True)
D2 = TypeVar("D2", bound=Dataset, contravariant=True)
D3 = TypeVar("D3", bound=Dataset, contravariant=True)

# one alias per arity: 'Callable[[Dataset], Rows]' rejects a source() taking a subclass
_Source1 = Callable[[D1], Rows]
_Source2 = Callable[[D1, D2], Rows]
_Source3 = Callable[[D1, D2, D3], Rows]
# the same three, plus the tokenizer build_train hands whoever asks for it last
_Source1T = Callable[[D1, Tokenizer], Rows]
_Source2T = Callable[[D1, D2, Tokenizer], Rows]
_Source3T = Callable[[D1, D2, D3, Tokenizer], Rows]

SourceFn = Union[
  # def source(iris: Iris) -> Rows
  _Source1[Any],
  # def source(iris: Iris, weather: Weather) -> Rows
  _Source2[Any, Any],
  # def source(iris: Iris, weather: Weather, soil: Soil) -> Rows
  _Source3[Any, Any, Any],
  # def source(reviews: Reviews, tok: ifed.Tokenizer) -> Rows
  _Source1T[Any],
  _Source2T[Any, Any],
  _Source3T[Any, Any, Any],
]

# which String() fields are tokenized, and what the two columns each becomes are called
EmbNames = Union[
  # ['title', 'body'] -> title_input_ids, title_attention_mask, body_input_ids, ...
  List[str],
  Tuple[str, ...],
  # {'text': ('input_ids', 'attention_mask')} -> those two names, as given
  Dict[str, Union[Tuple[str, str], List[str]]],
]

LossFn = Union[
  # def loss(output: Output, target: Target) -> LossValue
  Callable[[Output, Target], LossValue],
  # def loss(output: Output, target: Target, data: Rows) -> LossValue
  Callable[[Output, Target, Rows], LossValue],
]

EvaluateFn = Union[
  # def evaluate(output: Output, target: Target) -> Scores
  Callable[[Output, Target], Scores],
  # def evaluate(output: Output, target: Target, data: Rows) -> Scores
  Callable[[Output, Target, Rows], Scores],
]


class Evaluate:
  """A measuring function plus when to run it and how many rows to hold out.

  Args:
    fn: ``fn(output, target) -> Scores``, plus, by name, a ``data: Rows`` parameter for the
      rest of ``source()``'s columns. Every name it returns must be registered on ``metrics``
      first, which is what says how the score reduces; a name registered with
      ``register_histogram`` returns a ``List[float]`` of bin counts instead of a number.
      The stage itself is not passed: to read it, pass ``metrics=`` a ``Metrics``
      subclass whose ``update(output, target, ctx)`` runs alongside.
    holdout: Rows kept out of training and evaluated instead, as a fraction in (0, 1).
      Drawn at random each round, so an ordered dataset does not make it one-sided.
    at: When to run, a bitmask of ``EvalStage`` values combined with ``|``.
  """

  def __init__(self, fn: EvaluateFn, *, holdout: float = 0.2,
               at: "EvalStage" = EvalStage.AFTER_TRAIN):
    self.fn = fn
    self.holdout = holdout
    self.at = at


# read-only config, so one instance is the default for every build
_FEDAVG = FedAvg()


def build_train(*, net: torch.nn.Module,
                source: Union[SourceFn, Type[Dataset], torch.nn.Module],
                loss: LossFn,
                target: Optional[str] = None,
                features: Optional[List[str]] = None,
                features_emb: Optional[EmbNames] = None,
                batch_size: Optional[int] = 32,
                shuffle: bool = True,
                evaluate: Union[Evaluate, EvaluateFn, None] = None,
                metrics: Optional[Metrics] = None,
                strategy: Strategy = _FEDAVG,
                tokenizer: Optional[torch.ScriptObject] = None,
                input_dir: Union[str, "os.PathLike", None] = None) -> Plan:
  """Assemble a training ``Plan`` around ``net``, which knows nothing about IFED.

  The floor is a dataset, a net and a loss::

    plan = ifed.build_train(net=MyNet(), source=Iris, loss=Loss.cross_entropy)

  Args:
    net: The ``nn.Module`` to train, and the plan's name. One instance per build; it becomes
      the ``net`` submodule, and the prefix is stripped again on the wire so the parameters a
      task returns load straight into a fresh ``net`` of the same class. Its own ``forward``
      decides what it is handed, so nothing about the module has to be written for IFED: one
      parameter reads the ``features`` columns cat'd into one float tensor, and two or more
      read the columns their own names match. A model TorchScript cannot compile -- one with
      ``**kwargs``, or a Hugging Face class -- can be handed over already traced:
      ``torch.jit.trace`` keeps its argument names, so the columns still bind by name, and a
      tuple output is read as its first element.
    source: A ``Dataset`` class, a free ``source(data: MyDataset) -> Dict[str, Tensor]``
      function, or a stateful ``nn.Module`` whose ``forward`` has that same signature. A
      module is useful when preprocessing owns scripted configuration such as category
      vocabularies or normalization factors. A class gets you ``return data.tensors()``, plus
      ``target`` defaulting to its last numeric field; a function or module can join datasets,
      rename, or compute columns and must name ``target=`` itself. Either way ``source()``
      builds what the net reads, so nothing else reshapes the data.
    loss: ``loss(output, target) -> Tensor``, or the same with a third ``data`` parameter for
      the rest of ``source()``'s columns. ``Loss.cross_entropy``, ``Loss.mse`` and
      ``Loss.bce`` are shipped. No ``self``: the row count and the mean loss the server
      needs are counted around the call.
    target: The schema field the loss reads, and the one field left out of the features.
      Defaults to the last numeric field when ``source`` is a ``Dataset`` class.
    features: The schema fields concatenated into the net's input, in order. Defaults to
      every numeric field except ``target``, and is refused when the net reads the columns
      by name.
    features_emb: The ``String()`` fields ``tokenizer=`` turns into token columns, and what
      the two columns each field becomes are called. It names fields, never columns, and takes
      either a list or a dict. Omitted, every ``String()`` field the dataset declares is
      tokenized, in declaration order, into ``<field>_input_ids`` and
      ``<field>_attention_mask``.

      A **list** -- or a tuple -- picks the fields, and the order it names them is the order
      they are tokenized in. The columns keep the default names, so ``['body']`` gives
      ``body_input_ids`` and ``body_attention_mask``, and ``title`` is not tokenized at all::

        features_emb=['body']
        features_emb=['body', 'title']

      A **dict** picks the same fields and names their columns: the key is the field, the value
      is the pair ``(ids, mask)``. Both names are given, so nothing is derived::

        features_emb={'text': ('input_ids', 'attention_mask')}
        features_emb={'title': ('a_input_ids', 'a_mask'),
                      'body': ('b_input_ids', 'b_mask')}

      Naming the columns is what lets a stock ``forward(input_ids, attention_mask)`` bind while
      more than one field is tokenized: a parameter finds ``<field>_<name>`` only when exactly
      one column matches, and the dict gives it the exact name instead.

      Refused, each saying so: a bare string, an empty list or dict, a field the dataset does
      not declare, a numeric field (those go in ``features=``), the same field twice, a dict
      entry that is not two names, a column named after a field the dataset declares (it would
      replace that field's own column), the same column name twice, a column name ``forward``
      cannot take as a parameter, no ``tokenizer=``, and ``source=`` a function of your own --
      that one calls ``tokenize()`` itself and names the columns it returns.
    batch_size: Samples per batch. ``None`` is the whole dataset in one batch.
    shuffle: Shuffle the training data each epoch.
    evaluate: ``Evaluate(fn, holdout=..., at=...)``, or a bare ``fn`` for its defaults.
      Holding rows out re-orders ``source()``'s rows at random each round, so the holdout
      is not one end of a sorted column.
    metrics: The accumulator ``evaluate`` measures into, and the one the round's own
      ``n_sum``/``loss_avg`` are added to. Defaults to ``Metrics()``; pass
      ``BinaryMetrics()``, ``MulticlassMetrics(n)`` or ``RegressionMetrics()`` to get a
      confusion matrix or an error sum from ``evaluate`` for free. Its
      ``register_avg/_sum/_min/_max/_histogram(*names)`` declare every name ``evaluate``
      records and how each reduces, inside the agent and across them:
      ``Metrics().register_avg("acc").register_max("worst_batch")``.
    strategy: The object owning the four server phases -- ``init``, ``prepare``,
      ``aggregate``, ``finalize`` -- and the agents' ``optimizer``, ``local_epochs`` and
      ``export``. Defaults to ``FedAvg()``. ``FedSgd()`` is the other one
      shipped; for anything else subclass either and override the phase you want, or write a
      class with those four methods.
    tokenizer: An ``ifed.Tokenizer.from_file(...)``, baked into the compiled model, so no
      tokenizer.json ships to the agents. With ``source=`` a Dataset class every ``String()``
      field it declares is tokenized for free, into ``<field>_input_ids`` and
      ``<field>_attention_mask``; with a ``source()`` of your own it arrives as the last
      parameter, annotated ``ifed.Tokenizer``, and you name the columns yourself. The path it
      was loaded from is read where you call ``from_file``, not where the build stands. The net
      is yours, so size its embedding with ``tok.vocab_size()`` and ``tok.pad_id()``; an
      off-the-shelf ``forward(input_ids, attention_mask)`` finds both columns by name.
    input_dir: The directory the build reads from: it is where the compile step stands, so a
      relative path in the model's ``__init__``, in ``init()`` or in a callback resolves
      against it. Must exist. Defaults to the caller's directory.
  """
  if not isinstance(net, torch.nn.Module):
    raise TypeError(f"build_train(net=...) takes an nn.Module, got {type(net).__name__}.")
  name = _net_name(net)

  if tokenizer is not None and not _is_tokenizer(tokenizer):
    raise TypeError(
      f"build_train(tokenizer=...) takes what ifed.Tokenizer.from_file(path, max_len) returns "
      f"-- a native tokenizer with the tokenizer.json baked in -- got "
      f"{type(tokenizer).__name__}."
    )

  # the Dataset metaclass returns a generated view class, so this marker is the only test
  from_class = getattr(source, "_ifed_dataset", False) is True
  source_is_module = isinstance(source, torch.nn.Module)
  if from_class:
    datasets = (source,)
    source = None
  elif source_is_module:
    _require_source_module(source)
    datasets, tok_param = _source_datasets(source.forward)
    if tok_param is not None:
      raise ValueError(
        "build_train(source=nn.Module) does not support tokenizer= yet; use a free source() "
        "function when tokenization is needed."
      )
  elif not inspect.isfunction(source):
    raise TypeError(
      f"build_train(source=...) takes a plain function '{_SOURCE_SHAPE}', an nn.Module, or "
      f"a Dataset class to get one for free, got {type(source).__name__}."
    )
  else:
    _require_free_fn("source", source, _SOURCE_SHAPE, (1, 2, 3, 4))
    datasets, tok_param = _source_datasets(source)
    if tok_param is not None and tokenizer is None:
      raise ValueError(
        f"source() takes {tok_param!r} annotated ifed.Tokenizer and build_train got no "
        f"tokenizer= to fill it with. Pass tokenizer=ifed.Tokenizer.from_file(path, max_len)."
      )
    if tok_param is None and tokenizer is not None:
      raise ValueError(
        f"build_train(tokenizer=...) is only reachable through source(), and this one takes "
        f"no parameter for it. Write '{_TOKENIZER_SHAPE}', where the tokenizer comes last."
      )

  schema = _field_names(datasets, tensors_only=False)
  tensor_names = _field_names(datasets, tensors_only=True)
  text_names = [f for f in schema if f not in tensor_names]
  auto_tokenized = from_class and tokenizer is not None
  if auto_tokenized and not text_names:
    raise ValueError(
      f"build_train(tokenizer=...) tokenizes the string fields of source=, and "
      f"{_label(datasets)} declares none: its fields are {schema}. Declare the text as "
      f"String(), or drop tokenizer=."
    )
  emb_names, emb_ids, emb_mask = _resolve_emb(
    features_emb, from_class, tokenizer, text_names, datasets, schema,
  )
  tokenized_names = [c for pair in zip(emb_ids, emb_mask) for c in pair]

  loss_arity = _require_free_fn("loss", loss, _LOSS_SHAPE, (2, 3))
  evaluate = Evaluate(evaluate) if callable(evaluate) else evaluate
  if evaluate is not None and not isinstance(evaluate, Evaluate):
    raise TypeError(
      f"build_train(evaluate=...) takes Evaluate(fn, holdout=..., at=...), or a bare fn for "
      f"its defaults, got {type(evaluate).__name__}."
    )
  evaluate_extras = ()
  if evaluate is not None:
    evaluate_extras = _require_extras(
      "evaluate", evaluate.fn, _EVALUATE_SHAPE, 2, _EVALUATE_EXTRAS,
    )

  if target is None and from_class and tensor_names:
    target = tensor_names[-1]
  if target is None:
    raise ValueError(
      f"build_train needs target=<field name>: the loss reads that field, and it is the one "
      f"field left out of the features. {_label(datasets)} declares {schema}. It only defaults "
      f"when source= is a Dataset class."
    )
  # a written source() can compute a column, so only the names it cannot produce are refused
  if from_class and target not in schema:
    raise ValueError(
      f"build_train(target={target!r}) is not a field of {_label(datasets)}, whose fields "
      f"are {schema}, and source= is that class, so source() returns exactly those."
    )
  if target in schema and target not in tensor_names:
    raise ValueError(
      f"build_train(target={target!r}) is a string field of {_label(datasets)}, and "
      f"data.tensors() does not return those, so the agent would fail looking the name up. "
      f"Declare a numeric field for the label, or compute one in source()."
    )

  if _net_takes_rows(net):
    raise ValueError(
      f"{name}.forward is annotated Dict[str, torch.Tensor], which is FederatedModel's own "
      f"contract rather than a shape build_train fills. Name its parameters after the columns "
      f"source() returns, up to {max(_NAMED_FORWARDS)} of them, or write the model by hand if "
      f"it has to read the rows dict itself."
    )
  unwrap = _net_returns_tuple(net, name)
  net_params = _forward_params(net)
  bound: List[str] = []
  if len(net_params) > max(_NAMED_FORWARDS):
    raise ValueError(
      f"{name}.forward takes {len(net_params)} parameters and build_train fills at most "
      f"{max(_NAMED_FORWARDS)} by name. Return fewer, wider columns from source(), or write "
      f"the model by hand."
    )
  known = (tensor_names + tokenized_names) if from_class else None
  # one parameter reads a column only when it names one; with a source() of your own the names
  # are unknowable, so there a lone parameter is always handed the cat'd tensor
  lone_column = (
    len(net_params) == 1 and known is not None
    and _column_for(net_params[0][0], known) is not None
  )
  if len(net_params) > 1 or lone_column:
    bound = _bind_forward(name, net_params, known, target)
  # only the cat'd tensor has to be float, and only it leaves the string columns behind
  if auto_tokenized and not bound:
    raise ValueError(
      f"build_train(tokenizer=...) tokenized {emb_names} into {sorted(tokenized_names)}, "
      f"int64 ids an embedding reads, and {name}.forward takes one "
      f"parameter named {net_params[0][0]!r}, which matches none of them, so it is handed one "
      f"cat'd float tensor of the numeric fields. Name it after a column: {sorted(known)}."
    )
  if bound:
    if features is not None:
      how = f"names its columns itself: its parameters read {bound}"
      raise ValueError(
        f"build_train(features=...) names the columns that are cat'd into the one tensor "
        f"forward reads, and {name}.forward {how}. Nothing would read features=, so drop it "
        f"and pick the columns in {name}.forward, or stop returning them from source()."
      )
    feature_names = []
  elif features is None:
    feature_names = [f for f in tensor_names if f != target]
  else:
    if not isinstance(features, (list, tuple)):
      raise TypeError(
        f"build_train(features=...) takes a list of field names, got "
        f"{type(features).__name__}. Write features=['one_name'] even for a single field."
      )
    unknown = [f for f in features if f not in schema]
    if from_class and unknown:
      raise ValueError(
        f"build_train(features=...) names {unknown}, which {_label(datasets)} does not "
        f"declare; its fields are {schema}. source= is that class, so source() returns "
        f"exactly those; pass a source() of your own to compute a column."
      )
    text = [f for f in features if f in schema and f not in tensor_names]
    if text:
      raise ValueError(
        f"build_train(features=...) names {text}, which {_label(datasets)} declares as string "
        f"fields. data.tensors() does not return them, so the agent would fail looking the "
        f"name up. Declare numeric fields for them, or compute them in source()."
      )
    if target in features:
      raise ValueError(
        f"build_train(features=...) names target={target!r} as a feature, so the net would "
        f"read the label it is asked to predict. Drop it from features=."
      )
    repeated = sorted(f for f, n in collections.Counter(features).items() if n > 1)
    if repeated:
      raise ValueError(
        f"build_train(features=...) names {repeated} more than once, so the net would read the "
        f"same column twice instead of the field you meant. Name each field once."
      )
    feature_names = list(features)
  if not bound and not feature_names:
    raise ValueError(
      f"build_train resolved an empty feature list, so the net would have nothing to read: "
      f"{_label(datasets)} declares {schema}, target={target!r} is excluded, and string fields "
      f"do not reach data.tensors(). Pass features= naming numeric fields."
    )

  if metrics is None:
    metrics = Metrics()
  elif not isinstance(metrics, Metrics):
    raise TypeError(
      f"build_train(metrics=...) takes an ifed.Metrics -- Metrics(), BinaryMetrics(), "
      f"MulticlassMetrics(n), RegressionMetrics(), or a subclass of your own -- got "
      f"{type(metrics).__name__}."
    )
  # an accumulator with update() has its own names, so it may legitimately register none
  if evaluate is not None and not metrics.registered() and not hasattr(type(metrics), "update"):
    raise ValueError(
      f"build_train(evaluate=...) records names, and every one of them is registered on "
      f"metrics= first -- that registration is what says how the score reduces across agents. "
      f"Nothing is registered on this {type(metrics).__name__}. Pass "
      f"metrics=Metrics().register_avg('acc'), or register_sum/_min/_max/_histogram."
    )

  # the weights a server-side step starts from are the ones this net bakes into the model, so
  # the caller never passes them; copy first, one strategy instance may build more than one plan
  if getattr(strategy, "seed", _UNSET) is None:
    strategy = copy.copy(strategy)
    strategy.seed = {
      name: value.detach().clone()
      for name, value in net.named_parameters() if value.requires_grad
    }

  phases = {}
  for phase, (shape, arity) in _PHASES.items():
    fn = getattr(strategy, phase, None)
    if not callable(fn):
      raise ValueError(
        f"build_train(strategy={type(strategy).__name__}) has no callable {phase}(); a strategy "
        f"owns all four server phases -- init, prepare, aggregate and finalize. Subclass "
        f"FedAvg or FedSgd and override the one you want to change."
      )
    phases[phase] = fn
    _require_phase_arity(phase, fn, shape, arity)
  _require_agent_state_annotation(phases["aggregate"])

  optimizer = getattr(strategy, "optimizer", _UNSET)
  optimizer = Optimizer.Sgd() if optimizer is _UNSET else optimizer
  local_epochs = getattr(strategy, "local_epochs", 1)
  export = getattr(strategy, "export", None)

  if optimizer is not None and not isinstance(optimizer, _OptimizerBase):
    raise TypeError(
      f"strategy.optimizer takes an Optimizer instance like Optimizer.Sgd(lr=0.01), got "
      f"{optimizer!r}. None is FedSGD, as everywhere else in the SDK -- agents send raw "
      f"gradients -- which is what FedSgd sets."
    )
  # bool is an int, and 0 or a negative reach the wire as one full batch, same as None
  if batch_size is not None and (isinstance(batch_size, bool)
                                 or not isinstance(batch_size, int) or batch_size < 1):
    raise TypeError(
      f"build_train(batch_size=...) takes a positive int or None for one full batch, got "
      f"{batch_size!r}."
    )
  if not isinstance(shuffle, bool):
    raise TypeError(
      f"build_train(shuffle=...) takes True or False, got {shuffle!r}; anything else reaches "
      f"the wire as bool(...), so a truthy value would shuffle after you asked it not to."
    )
  if export is not None and not callable(export):
    raise TypeError(
      f"strategy.export is what task.export(dir) calls, so it takes a callable, got {export!r}."
    )
  if input_dir is not None:
    if not isinstance(input_dir, (str, os.PathLike)):
      raise TypeError(
        f"build_train(input_dir=...) is the directory the build reads its files from, so it "
        f"takes a path, got {input_dir!r}."
      )
    input_dir = os.path.realpath(os.fspath(input_dir))
    if not os.path.isdir(input_dir):
      raise ValueError(
        f"build_train(input_dir={input_dir!r}) is not a directory. It is where the build reads "
        f"its files, so it has to exist before the plan is built."
      )

  train_evaluate = None
  if evaluate is not None:
    if not isinstance(evaluate.holdout, float) or not (0.0 < evaluate.holdout < 1.0):
      raise ValueError(
        f"Evaluate(holdout=...) is the fraction of each agent's rows kept out of training and "
        f"evaluated instead, so it takes a float in (0, 1), got {evaluate.holdout!r}."
      )
    try:
      stage = int(evaluate.at)
    except (TypeError, ValueError):
      raise TypeError(
        f"Evaluate(at=...) takes EvalStage values combined with '|', got {evaluate.at!r}."
      ) from None
    if stage < 1 or stage > 7:
      raise ValueError(
        f"Evaluate(at=...) takes EvalStage.BEFORE_TRAIN, EvalStage.AFTER_EPOCH, "
        f"EvalStage.AFTER_TRAIN, or those combined with '|', got {evaluate.at!r}. "
        f"EvalStage.NONE would schedule nothing, so evaluate= would never run."
      )
    train_evaluate = TrainEvaluate(stage=evaluate.at, dataset_frac=evaluate.holdout)

  flow = Flow.Train(
    optimizer=optimizer,
    local_epochs=local_epochs,
    shuffle=shuffle,
    evaluate=train_evaluate,
  )
  _validate_flow(flow)
  epochs = int(flow.local_epochs)

  module = _new_module(name)
  methods = {
    "forward": _install("forward", _forward_template(bound, unwrap)),
    "loss": _install("loss", _template_loss, {"_IFED_USER_LOSS": loss}),
    "load": _install("load", _template_load),
    "dump": _install("dump", _template_dump),
  }
  injected = {f"_IFED_D{i}": dataset for i, dataset in enumerate(datasets)}
  if source is not None and not source_is_module:
    injected["_IFED_USER_SOURCE"] = (
      _bind_tokenizer(source) if tokenizer is not None else source
    )
  # a fresh row order each round is only worth its cost when a holdout is drawn from it
  injected["_IFED_PERMUTE"] = _permute if evaluate is not None else _asis
  methods["source"] = _install(
    "source",
    _SOURCE_TEMPLATES[len(datasets) - 1],
    injected,
    {f"d{i}": dataset for i, dataset in enumerate(datasets)},
  )
  if evaluate is not None:
    methods["_track"] = _install(
      "_track",
      _template_track_update if hasattr(type(metrics), "update") else _template_track,
    )
    methods["evaluate"] = _install(
      "evaluate", _template_eval, {"_IFED_USER_EVALUATE": evaluate.fn},
    )

  def __init__(self):
    FederatedModel.__init__(self, flow=flow, batch_size=batch_size)
    self.net = net
    self.source_module = source if source_is_module else torch.nn.Identity()
    self.metrics = metrics
    self.features = list(feature_names)
    for index, column in enumerate(bound):
      setattr(self, f"arg{index}", column)
    self.target = target
    self.prefix = _PREFIX
    self.epochs = epochs
    self.loss_data = loss_arity == 3
    self.eval_data = "data" in evaluate_extras
    self.has_tok = tokenizer is not None
    self.from_class = from_class
    self.source_is_module = source_is_module
    self.emb = list(emb_names)
    self.emb_ids = list(emb_ids)
    self.emb_mask = list(emb_mask)
    if tokenizer is not None:
      self.tok = tokenizer
    self.register_buffer("rows", torch.zeros(1))
    self.register_buffer("loss_sum", torch.zeros(1))

  attributes = {
    "__init__": __init__,
    "__module__": module.__name__,
    # underscored, so entry.py leaves them out of the TorchScript surface
    "_ifed_local": _local.Spec(datasets=tuple(datasets), batch_size=batch_size),
    "_ifed_loss": classmethod(_local.loss),
    # the weights round one starts from when the server carries none; it is already a submodule,
    # so this is the same object under a name Plan.init_state reaches without instantiating
    "_ifed_net": net,
    # TorchScript reads Final off the class annotations, which is what makes these constants
    "__annotations__": {
      "features": Final[List[str]],
      # Final, so each name is a constant the dict lookup in forward compiles against
      **{f"arg{index}": Final[str] for index in range(len(bound))},
      "target": Final[str],
      "prefix": Final[str],
      "epochs": Final[int],
      # Final, so the templates' data-or-no-data branch folds away before TorchScript sees it
      "loss_data": Final[bool],
      "eval_data": Final[bool],
      "has_tok": Final[bool],
      "from_class": Final[bool],
      "source_is_module": Final[bool],
      "emb": Final[List[str]],
      "emb_ids": Final[List[str]],
      "emb_mask": Final[List[str]],
    },
    **methods,
  }
  model = type(name, (FederatedModel,), attributes)
  setattr(module, name, model)

  return Plan(
    model=model,
    init=phases["init"],
    prepare=phases["prepare"],
    aggregate=phases["aggregate"],
    finalize=phases["finalize"],
    export=export,
    input_dir=input_dir,
  )


def _resolve_emb(features_emb, from_class, tokenizer, text_names, datasets, schema):
  """The ``String()`` fields the generated ``source()`` tokenizes, and the columns each becomes.

  Returns the field names in the order they are tokenized, and the ids and mask column name
  each one writes, as three lists of the same length.
  """
  if features_emb is None:
    fields = list(text_names) if from_class and tokenizer is not None else []
    return fields, [f"{f}_{_IDS}" for f in fields], [f"{f}_{_MASK}" for f in fields]
  if not isinstance(features_emb, (list, tuple, dict)):
    raise TypeError(
      f"build_train(features_emb=...) takes a list of String() field names, or a dict naming "
      f"the columns each field becomes, got {type(features_emb).__name__}. Write "
      f"features_emb=['text'] even for a single field."
    )
  fields = list(features_emb)
  if not from_class:
    raise ValueError(
      f"build_train(features_emb={fields}) names the fields the generated "
      f"source() tokenizes, and source= is a function of your own. Call "
      f"data.<field>.tokenize(tok) in it and name the columns it returns."
    )
  if tokenizer is None:
    raise ValueError(
      f"build_train(features_emb={fields}) needs a tokenizer to turn those "
      f"fields into token columns. Pass tokenizer=ifed.Tokenizer.from_file(path, max_len)."
    )
  if not fields:
    empty = "{}" if isinstance(features_emb, dict) else "[]"
    raise ValueError(
      f"build_train(features_emb={empty}) names no field, so nothing would be tokenized. Name "
      f"a String() field, or drop features_emb= to tokenize every one of them."
    )
  unknown = [f for f in fields if f not in schema]
  if unknown:
    raise ValueError(
      f"build_train(features_emb=...) names {unknown}, which {_label(datasets)} does not "
      f"declare; its fields are {schema}."
    )
  numeric = [f for f in fields if f not in text_names]
  if numeric:
    raise ValueError(
      f"build_train(features_emb=...) names {numeric}, which {_label(datasets)} declares as "
      f"numeric fields. Only String() fields are tokenized; its string fields are "
      f"{text_names}. Pass numeric fields as features= instead."
    )
  repeated = sorted(f for f, n in collections.Counter(fields).items() if n > 1)
  if repeated:
    raise ValueError(
      f"build_train(features_emb=...) names {repeated} more than once, so the same field "
      f"would be tokenized twice into the same columns. Name each field once."
    )
  ids, mask = _emb_columns(features_emb, fields)
  columns = ids + mask
  clash = sorted({c for c in columns if c in schema})
  if clash:
    raise ValueError(
      f"build_train(features_emb=...) would write {clash}, which {_label(datasets)} declares "
      f"as fields of its own, so the token column would replace the field's. Name the columns "
      f"something else."
    )
  collided = sorted(c for c, n in collections.Counter(columns).items() if n > 1)
  if collided:
    raise ValueError(
      f"build_train(features_emb=...) gives {collided} to more than one column, so one would "
      f"overwrite the other. Every column carries its own name."
    )
  unreadable = sorted(c for c in columns if not c.isidentifier())
  if unreadable:
    raise ValueError(
      f"build_train(features_emb=...) names the columns {unreadable}, which forward cannot "
      f"take as parameter names, so nothing could read them. Name them like identifiers."
    )
  return fields, ids, mask


def _emb_columns(features_emb, fields):
  """The ids and mask column each field writes: the defaults, or the two names a dict gives."""
  if not isinstance(features_emb, dict):
    return [f"{f}_{_IDS}" for f in fields], [f"{f}_{_MASK}" for f in fields]
  ids, mask = [], []
  for field in fields:
    names = features_emb[field]
    if (isinstance(names, (list, tuple)) and len(names) == 2
        and all(isinstance(n, str) for n in names)):
      ids.append(names[0])
      mask.append(names[1])
    else:
      # one name would leave the mask's to a rule the line does not show
      shown = f"({names!r}, {_MASK!r})" if isinstance(names, str) else "('<ids>', '<mask>')"
      raise TypeError(
        f"build_train(features_emb=...) gives {field!r} {names!r}, and a dict gives each field "
        f"the two column names it becomes: {field!r}: {shown}."
      )
  return ids, mask


def _forward_template(bound: List[str], unwrap: bool):
  """``forward``'s two shapes: the columns its parameters name, or one cat'd feature tensor."""
  if bound:
    return (_NAMED_FORWARDS_FIRST if unwrap else _NAMED_FORWARDS)[len(bound)]
  return _template_forward_first if unwrap else _template_forward


def _net_schema(net):
  """A scripted or traced net carries its signature as a TorchScript schema, not a Python one."""
  return getattr(getattr(net, "forward", None), "schema", None)


def _net_name(net) -> str:
  """The net's own class name, which a traced module keeps only inside its schema."""
  schema = _net_schema(net)
  if schema is None or not schema.arguments:
    return type(net).__name__
  # '__torch__.___torch_mangle_2.Ext' -- the class name is the last component
  return str(schema.arguments[0].type).split(".")[-1]


def _net_returns_tuple(net, name: str) -> bool:
  """Whether ``forward``'s outputs arrive as a tuple, as a traced model's do."""
  schema = _net_schema(net)
  if schema is None:
    return False
  returned = str(schema.returns[0].type) if schema.returns else "Tensor"
  if returned.startswith("Tuple["):
    return True
  if returned == "Tensor":
    return False
  raise ValueError(
    f"{name}.forward returns {returned}, and build_train reads either one tensor or the first "
    f"element of a tuple. A Hugging Face model returns a tuple once its config has "
    f"return_dict=False, so set that before you trace it."
  )


def _forward_params(net) -> List[Tuple[str, bool]]:
  """``forward``'s parameters after ``self``, each with whether it has a default."""
  schema = _net_schema(net)
  if schema is not None:
    # a trace keeps only the arguments it was traced with, so every one of them is required
    return [(a.name, a.has_default_value()) for a in schema.arguments[1:]]
  forward = getattr(type(net), "forward", None)
  if forward is None:
    return []
  try:
    params = list(inspect.signature(forward).parameters.values())
  except Exception:
    return []
  return [
    (p.name, p.default is not inspect.Parameter.empty)
    for p in params
    if p.name != "self" and p.kind in (p.POSITIONAL_ONLY, p.POSITIONAL_OR_KEYWORD)
  ]


def _column_for(param: str, columns: Optional[List[str]]) -> Optional[str]:
  """The column a parameter reads: its own name, or the one field prefixing it."""
  if columns is None:
    return param
  if param in columns:
    return param
  # 'input_ids' also finds the tokenizer's '<field>_input_ids', as long as one field has it
  suffixed = [c for c in columns if c.endswith("_" + param)]
  return suffixed[0] if len(suffixed) == 1 else None


def _bind_forward(name: str, params: List[Tuple[str, bool]], columns: Optional[List[str]],
                  target: str) -> List[str]:
  """The column each of ``forward``'s parameters reads, by its own name.

  ``columns`` is None for a ``source()`` of your own, whose keys are not knowable here, and the
  parameter names are then taken as the column names unchecked.
  """
  resolved = [_column_for(param, columns) for param, _ in params]
  taken = 0
  while taken < len(resolved) and resolved[taken] is not None:
    taken += 1
  later = [params[i][0] for i in range(taken, len(params)) if resolved[i] is not None]
  if later:
    raise ValueError(
      f"{name}.forward takes {params[taken][0]!r}, which matches no column, before {later}, "
      f"which do. build_train fills the parameters in order and cannot skip one, so move the "
      f"unmatched ones last, or name the column {params[taken][0]!r} in source()."
    )
  unmatched = [
    param for index, (param, has_default) in enumerate(params)
    if resolved[index] is None and not has_default
  ]
  if unmatched:
    param = unmatched[0]
    suffixed = [c for c in (columns or []) if c.endswith("_" + param)]
    fields = sorted(c[: -len(param) - 1] for c in suffixed)
    if len(suffixed) > 1:
      # several '<field>_<param>' means the columns are what to narrow, not the parameter
      named = (f"{fields[0]!r}: ({param!r}, '<mask>')" if param.endswith(_IDS)
               else f"{fields[0]!r}: ('<ids>', {param!r})")
      advice = (
        f"Pass features_emb=['{fields[0]}'] to tokenize one of {fields}, "
        f"features_emb={{{named}}} to call that column {param!r} outright, or rename the "
        f"parameter after the column it means."
      )
    else:
      advice = f"Rename the parameter, or return {param!r} from a source() of your own."
    raise ValueError(
      f"{name}.forward reads its columns by parameter name, and {param!r} matches none of "
      f"{sorted(columns or [])}"
      + (f" (nor exactly one '<field>_{param}': {sorted(suffixed)})" if suffixed else "")
      + f". {advice}"
    )
  bound = [column for column in resolved[:taken] if column is not None]
  if not bound:
    raise ValueError(
      f"{name}.forward resolved no columns at all, so the net would read nothing. Name its "
      f"parameters after the columns source() returns."
    )
  if target in bound:
    raise ValueError(
      f"{name}.forward takes a parameter that reads target={target!r}, so the net would be "
      f"handed the label it is asked to predict. Drop that parameter."
    )
  return bound


def _net_takes_rows(net) -> bool:
  """``Dict[str, Tensor]`` is the hand-written model's contract, and no library ships it."""
  schema = _net_schema(net)
  if schema is not None:
    args = schema.arguments[1:]
    return bool(args) and str(args[0].type) == "Dict[str, Tensor]"
  forward = getattr(type(net), "forward", None)
  if forward is None:
    return False
  try:
    params = [p for p in inspect.signature(forward).parameters if p != "self"]
    hint = get_type_hints(forward).get(params[0]) if params else None
  except Exception:
    return False
  return get_origin(hint) is dict and get_args(hint) == (str, torch.Tensor)


def _install(attr: str, template, inject: Optional[dict] = None,
             annotations: Optional[dict] = None):
  """A template under a new name, with the classes and functions its text names injected.

  TorchScript reads the annotations out of the template's own source text, so a name the
  text mentions has to resolve in the copy of the globals it compiles against.
  """
  globals_copy = dict(template.__globals__)
  if inject:
    globals_copy.update(inject)
  built = types.FunctionType(
    template.__code__, globals_copy, attr, template.__defaults__, template.__closure__,
  )
  built.__kwdefaults__ = template.__kwdefaults__
  built.__annotations__ = dict(template.__annotations__)
  if annotations:
    built.__annotations__.update(annotations)
  built.__qualname__ = attr
  return built


def _require_source_module(source: torch.nn.Module) -> None:
  """Validate the bound ``forward`` method of a stateful source module."""
  try:
    params = list(inspect.signature(source.forward).parameters.values())
  except (TypeError, ValueError):
    raise TypeError(
      f"build_train(source=nn.Module) could not read {type(source).__name__}.forward."
    ) from None
  _require_arity(
    f"build_train(source={type(source).__name__}).forward", params,
    _SOURCE_SHAPE, 1, len(_SOURCE_TEMPLATES),
  )


def _require_free_fn(kw: str, fn, shape: str, arities: Tuple[int, ...]) -> int:
  """A caller's own hook takes no ``self``: it is a free function, the wrapper has the self."""
  if not callable(fn):
    raise TypeError(f"build_train({kw}=...) takes a function '{shape}', got {fn!r}.")
  if isinstance(fn, staticmethod):
    fn = fn.__func__
  try:
    params = list(inspect.signature(fn).parameters.values())
  except (TypeError, ValueError):
    raise TypeError(
      f"build_train({kw}=...) takes a plain function '{shape}', and the signature of "
      f"{fn!r} could not be read."
    ) from None
  if params and params[0].name == "self":
    raise ValueError(
      f"build_train({kw}=...) is called as '{shape}' and takes no self: it is a plain "
      f"function, not a method of the model. Drop the self parameter."
    )
  taken = [p for p in params if p.kind is not p.KEYWORD_ONLY]
  star = next((p for p in taken if p.kind is p.VAR_POSITIONAL), None)
  if star is not None:
    raise ValueError(
      f"build_train({kw}=...) is called as '{shape}', and the one it got takes *{star.name}, "
      f"which does not say how many arguments it wants -- so write the parameters out, "
      f"{' or '.join(str(a) for a in arities)} of them."
    )
  if len(taken) not in arities:
    raise ValueError(
      f"build_train({kw}=...) is called as '{shape}' -- "
      f"{' or '.join(str(a) for a in arities)} parameters -- and the one it got takes "
      f"{len(taken)}."
    )
  return len(taken)


def _require_extras(kw: str, fn, shape: str, fixed: int, allowed: Tuple[str, ...]) -> tuple:
  """The parameters past the fixed ones are opt-ins, taken by name so their order is free."""
  _require_free_fn(kw, fn, shape, tuple(range(fixed, fixed + len(allowed) + 1)))
  if isinstance(fn, staticmethod):
    fn = fn.__func__
  extras = [p.name for p in inspect.signature(fn).parameters.values()][fixed:]
  unknown = [name for name in extras if name not in allowed]
  if unknown:
    raise ValueError(
      f"build_train({kw}=...) is called as '{shape}', and past its first {fixed} parameters it "
      f"only fills ones named {', '.join(allowed)} -- {', '.join(unknown)} would never be "
      f"filled. Rename the parameter, or drop it."
    )
  if len(set(extras)) != len(extras):
    raise ValueError(f"build_train({kw}=...) names {extras} and one of those twice.")
  return tuple(name for name in allowed if name in extras)


def _require_agent_state_annotation(fn) -> None:
  """The server reads the agent-state class off ``aggregate``'s annotation to decode the wire."""
  try:
    params = list(inspect.signature(fn).parameters.values())
    hint = get_type_hints(fn).get(params[0].name) if params else None
  except Exception:
    return
  if getattr(hint, "__args__", None):
    return
  raise ValueError(
    f"the aggregate phase decodes each agent's state from its own annotation, so its first "
    f"parameter takes a generic like 'list[AgentState]'; "
    f"{getattr(fn, '__qualname__', fn)} annotates it {hint!r}. Write "
    f"'def aggregate(self, agent_states: list[AgentState]) -> AggrState'."
  )


def _require_phase_arity(phase: str, fn, shape: str, arity: int) -> None:
  """A phase is called by position, so a wrong arity would only surface mid-round."""
  try:
    params = list(inspect.signature(fn).parameters.values())
  except (TypeError, ValueError):
    return
  _require_arity(f"the {phase} phase", params, shape, arity, arity)


def _require_arity(what: str, params: list, shape: str, least: int, most: Optional[int]) -> None:
  if any(p.kind is p.VAR_POSITIONAL or p.kind is p.VAR_KEYWORD for p in params):
    return
  taken = [p for p in params if p.kind is not p.KEYWORD_ONLY]
  needed = [p for p in taken if p.default is p.empty]
  if len(taken) < least or (most is not None and len(needed) > most):
    raise ValueError(
      f"{what} is called as '{shape}', and the one it got takes {len(taken)} parameters."
    )


def _new_module(name: str) -> types.ModuleType:
  """One module per build: the entry renders ``class Entry(<module>.<name>)``."""
  module = types.ModuleType("_ifed_built_" + name + "_" + str(next(_builds)))
  # a fabricated path would make the module look sourceless to inspect and to cloudpickle
  module.__file__ = __file__
  sys.modules[module.__name__] = module
  return module


def _source_datasets(source) -> Tuple[list, Optional[str]]:
  """The ``Dataset`` subclasses ``source()`` annotates, in order, and its tokenizer parameter."""
  params = list(inspect.signature(source).parameters)
  try:
    hints = get_type_hints(source)
  except Exception as e:
    raise ValueError(
      f"build_train could not resolve the type hints of "
      f"'{getattr(source, '__name__', source)}': {e}"
    ) from e
  found = []
  other = []
  tok_param = None
  for param in params:
    hint = hints.get(param)
    if _is_tokenizer_hint(hint):
      if param != params[-1]:
        raise ValueError(
          f"build_train hands source() the tokenizer last, and this one declares {param!r} "
          f"before {params[-1]!r}. Write '{_TOKENIZER_SHAPE}'."
        )
      tok_param = param
      continue
    if getattr(hint, "_ifed_dataset", False) is not True:
      other.append(param)
      continue
    if hint in found:
      raise ValueError(
        f"build_train(source=...) annotates {hint.__name__} twice. Datasets are bound by class "
        f"name, so declare {hint.__name__} once and read every field off that parameter."
      )
    found.append(hint)
  if not found:
    raise ValueError(
      f"build_train reads the dataset off source()'s annotation and "
      f"'{getattr(source, '__name__', source)}' annotates none. Write it as "
      f"'{_SOURCE_SHAPE}', where MyDataset subclasses ifed.Dataset."
    )
  if other:
    raise ValueError(
      f"build_train(source=...) declares {other}, which annotate no Dataset, and the entry "
      f"binds every parameter to a Dataset by name. Annotate them with Dataset subclasses "
      f"or drop them."
    )
  if len(found) > len(_SOURCE_TEMPLATES):
    raise ValueError(
      f"build_train(source=...) annotates {len(found)} datasets and joins at most "
      f"{len(_SOURCE_TEMPLATES)}. Read the rest through a dataset of their own."
    )
  return found, tok_param


def _is_tokenizer_hint(hint) -> bool:
  """``ifed.Tokenizer`` is the annotation to write; the native class resolves to a ScriptClass."""
  return hint is Tokenizer or isinstance(hint, torch.ScriptClass)


def _bind_tokenizer(source):
  """The user's ``source()`` under TorchScript, where ``ifed.Tokenizer`` is the native class.

  TorchScript reads the annotation out of the function's own source text, so the name that
  text spells has to resolve to the native class rather than to the plain Python one.
  """
  native = _native()
  inject = {"Tokenizer": native, "ifed": _IfedShim(native)}
  return _install(getattr(source, "__name__", "source"), source, inject)


class _IfedShim:
  """The ``ifed`` module with the native tokenizer in the plain class's place."""

  def __init__(self, native):
    self.Tokenizer = native

  def __getattr__(self, name):
    import ifed

    return getattr(ifed, name)


def _field_names(datasets: list, *, tensors_only: bool) -> list:
  """Schema field names across the source datasets, deduplicated in declaration order.

  ``tensors_only`` drops string fields, which ``data.tensors()`` does not return.
  """
  names = []
  for dataset in datasets:
    for field in dataset.schema:
      if tensors_only and field.dtype == "string":
        continue
      if field.name not in names:
        names.append(field.name)
  return names


def _label(datasets: list) -> str:
  return ", ".join(dataset.__name__ for dataset in datasets)
