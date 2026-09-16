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
  Callable, Dict, Final, List, Optional, Tuple, Type, Union, get_args, get_origin,
  get_type_hints,
)

import torch

from ifed.config import (
  EvalStage, FederatedModel, Flow, Optimizer, TrainEvaluate, _OptimizerBase,
  _validate_flow,
)
from ifed.builder.hooks import (
  _asis, _named_forward_template, _permute, _source_template, _template_dump, _template_eval,
  _template_forward, _template_forward_first,
  _template_load, _template_loss, _template_track,
  _template_track_update,
)
from ifed.builder import local as _local
from ifed.metrics import Metrics
from ifed.builder.strategies import FedAvg, Strategy
from ifed.task import Plan
from ifed.types import Dataset

# the net is a submodule, so dump_params() sees `net.fc1.weight`; the wire carries `fc1.weight`
_SOURCE_SHAPE = "def source(data: MyDataset) -> Rows"
# the same source(), written as a module's own method
_SOURCE_OBJ_SHAPE = "def forward(self, data: MyDataset) -> Rows"
_LOSS_SHAPE = "def loss(output: Output, target: Target) -> LossValue"
_EVALUATE_SHAPE = "def evaluate(output: Output, target: Target) -> Scores"
# what evaluate() may ask for past output and target
_EVALUATE_EXTRAS: Final = ("data",)

_PREFIX = "net."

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


class Source(torch.nn.Module):
  """A source with state: ``__init__`` holds the state, ``forward`` is the ``source()``.

  Subclass it for a transform that carries data -- a tokenizer, a vocabulary, a lookup table,
  a buffer -- and annotate ``forward`` with the datasets it reads.
  ``build_train(source=...)`` takes a subclass of this, not a bare ``nn.Module``.
  """


# what one evaluate() call measured: 'return {"acc": correct / rows}'. A list of numbers is
# a histogram: bin counts added up element-wise across agents.
Scores = Dict[str, Union[float, List[float]]]

# what forward() returned for the batch
Output = torch.Tensor

# the target column for the batch, as source() produced it
Target = torch.Tensor

# the one number loss() returns, still attached to the graph
LossValue = torch.Tensor

# def source(iris: Iris, weather: Weather) -> Rows: one parameter per dataset, however many
# those are, and each annotated with a Dataset subclass a 'Callable[[Dataset], ...]' rejects
SourceFn = Callable[..., Rows]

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
                source: Union[SourceFn, Source, Type[Dataset]],
                loss: LossFn,
                target: Optional[str] = None,
                features: Optional[List[str]] = None,
                batch_size: Optional[int] = 32,
                shuffle: bool = True,
                evaluate: Union[Evaluate, EvaluateFn, None] = None,
                metrics: Optional[Metrics] = None,
                strategy: Strategy = _FEDAVG,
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
    source: A ``Dataset`` class, a ``source(data: MyDataset) -> Rows`` function, or an
      ``ifed.Source`` instance whose ``forward`` is that function. A class gets you
      ``return data.tensors()``, plus ``target`` defaulting to its last numeric field; write
      a function when you join datasets, rename, or compute a column, and name ``target=``
      yourself. Subclass ``ifed.Source`` when the transform has data behind it -- a tokenizer,
      a vocabulary, a lookup table, a buffer: the instance becomes the ``src`` submodule, so
      everything it holds is baked into the compiled model and travels to every agent. Its
      parameters are not trained -- ``net=`` is what trains and what travels -- so a
      ``requires_grad`` parameter on it is refused. Either way ``source()`` builds what the
      net reads, so nothing else reshapes the data.
    loss: ``loss(output, target) -> Tensor``, or the same with a third ``data`` parameter for
      the rest of ``source()``'s columns. ``Loss.cross_entropy``, ``Loss.mse`` and
      ``Loss.bce`` are shipped. No ``self``: the row count and the mean loss the server
      needs are counted around the call.
    target: The schema field the loss reads, and the one field left out of the features.
      Defaults to the last numeric field when ``source`` is a ``Dataset`` class.
    features: The schema fields concatenated into the net's input, in order. Defaults to
      every numeric field except ``target``, and is refused when the net reads the columns
      by name.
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
    input_dir: The directory the build reads from: it is where the compile step stands, so a
      relative path in the model's ``__init__``, in ``init()`` or in a callback resolves
      against it. Must exist. Defaults to the caller's directory.
  """
  if not isinstance(net, torch.nn.Module):
    raise TypeError(f"build_train(net=...) takes an nn.Module, got {type(net).__name__}.")
  name = _net_name(net)

  # the Dataset metaclass returns a generated view class, so this marker is the only test
  from_class = getattr(source, "_ifed_dataset", False) is True
  source_obj = None
  if from_class:
    datasets = (source,)
    source = None
  elif isinstance(source, torch.nn.Module):
    source_obj = source
    datasets = _source_module(source_obj, net)
    source = None
  elif not inspect.isfunction(source):
    raise TypeError(
      f"build_train(source=...) takes a Dataset class, a plain function '{_SOURCE_SHAPE}', or "
      f"an ifed.Source instance whose forward is that function, got {source!r}."
    )
  else:
    # shape only, no ceiling: _source_datasets reads whatever datasets the annotations name
    _free_fn_arity("source", source, _SOURCE_SHAPE, None)
    datasets = _source_datasets(source)

  schema = _field_names(datasets, tensors_only=False)
  tensor_names = _field_names(datasets, tensors_only=True)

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
      f"source() returns, or write the model by hand if it has to read the rows dict itself."
    )
  unwrap = _net_returns_tuple(net, name)
  net_params = _forward_params(net)
  bound: List[str] = []
  if len(net_params) == 1 and not from_class and net_params[0][0] in tensor_names:
    param = net_params[0][0]
    raise ValueError(
      f"{name}.forward's one parameter {param!r} names a field of {_label(datasets)}, and "
      f"source= is a source() of your own, whose columns build_train cannot know -- so it "
      f"cannot tell whether {param!r} asks for the column of that name or for every feature "
      f"cat'd into one tensor, which is what a lone parameter is handed. Give the net a second "
      f"parameter and each one binds to the column of its own name, with the body free to "
      f"ignore either; or rename {param!r} if the cat'd tensor was what you meant."
    )
  known = tensor_names if from_class else None
  # one parameter reads a column only when it names one; with a source() of your own the names
  # are unknowable, so there a lone parameter is always handed the cat'd tensor
  lone_column = len(net_params) == 1 and known is not None and net_params[0][0] in known
  if len(net_params) > 1 or lone_column:
    bound = _bind_forward(name, net_params, known, target)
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
    empty = (
      f"build_train resolved an empty feature list, so the net would have nothing to read: "
      f"{_label(datasets)} declares {schema}, target={target!r} is excluded, and string fields "
      f"do not reach data.tensors(). "
    )
    # a written source()'s keys are unknowable, so features= is the wrong advice for one parameter
    if not from_class and len(net_params) == 1:
      param = net_params[0][0]
      raise ValueError(
        f"{empty}{name}.forward's one parameter {param!r} cannot be bound by name either: "
        f"source= is a source() of your own, whose columns build_train cannot know, so a lone "
        f"parameter is always the cat'd tensor. Give the net a second parameter and both bind "
        f"to the columns of their own names, with the body free to ignore either one, as long as "
        f"source() returns both. features= names float columns only: the cat'd tensor is "
        f".float(), so int64 ids would reach an nn.Embedding as floats."
      )
    raise ValueError(f"{empty}Pass features= naming numeric fields.")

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
  # nothing to inject for a source object: self.src(...) is a submodule call
  if source is not None:
    injected["_IFED_USER_SOURCE"] = source
  # a fresh row order each round is only worth its cost when a holdout is drawn from it
  injected["_IFED_PERMUTE"] = _permute if evaluate is not None else _asis
  shape = "class" if from_class else "obj" if source_obj is not None else "fn"
  methods["source"] = _install(
    "source",
    _source_template(len(datasets), shape),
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
    if source_obj is not None:
      _refuse_trainable_source(source_obj)
      self.src = source_obj
    self.metrics = metrics
    self.features = list(feature_names)
    self.target = target
    self.prefix = _PREFIX
    self.epochs = epochs
    self.loss_data = loss_arity == 3
    self.eval_data = "data" in evaluate_extras
    self.from_obj = source_obj is not None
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
      "target": Final[str],
      "prefix": Final[str],
      "epochs": Final[int],
      # Final, so the templates' data-or-no-data branch folds away before TorchScript sees it
      "loss_data": Final[bool],
      "eval_data": Final[bool],
      "from_obj": Final[bool],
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


def _source_module(source: torch.nn.Module, net: torch.nn.Module) -> list:
  """The datasets a source module's ``forward`` annotates, once the module itself passes."""
  label = type(source).__name__
  if source is net:
    raise ValueError(
      f"build_train got the same {label} as net= and source=, and the two have different jobs: "
      f"net= is trained and its parameters travel to the agents and back every round, while "
      f"source= only turns a dataset into columns and is baked into the model. Pass source= a "
      f"module of its own, a 'def source(data: MyDataset) -> Rows' function, or the Dataset "
      f"class to get one for free."
    )
  if isinstance(source, torch.jit.ScriptModule):
    raise TypeError(
      f"build_train(source=...) takes an unscripted ifed.Source and got a scripted or traced "
      f"module. source()'s datasets are read off its forward annotations, which a ScriptModule "
      f"no longer carries, and a trace could never have run on a Dataset view in the first "
      f"place. Pass the module itself -- build_train scripts it. Only net= takes a traced "
      f"module."
    )
  if not isinstance(source, Source):
    raise TypeError(
      f"build_train(source=...) takes a module that subclasses ifed.Source, and {label} "
      f"subclasses nn.Module directly. ifed.Source is what marks a module as the transform "
      f"rather than the net: its forward is called as source(), its state is baked into the "
      f"compiled model, and its parameters never travel. Write 'class {label}(ifed.Source)'."
    )
  if type(source).forward is torch.nn.Module.forward:
    raise ValueError(
      f"{label} subclasses ifed.Source and defines no forward, and forward is the method "
      f"build_train calls as source() -- the name on the class is forward, not source. Write "
      f"'def forward(self, data: MyDataset) -> Dict[str, torch.Tensor]' on it."
    )
  _refuse_trainable_source(source)
  forward = type(source).forward
  datasets = _source_datasets(forward, skip_self=True)
  returned = get_type_hints(forward).get("return")
  if get_origin(returned) is not dict or get_args(returned) != (str, torch.Tensor):
    raise ValueError(
      f"{label}.forward is what build_train calls as source(), so it is annotated "
      f"'-> Dict[str, torch.Tensor]' -- one tensor per column, the ifed.Rows alias -- and this "
      f"one is not. Write 'def forward(self, data: MyDataset) -> Dict[str, torch.Tensor]'."
    )
  return datasets


def _refuse_trainable_source(source: torch.nn.Module) -> None:
  """Checked again in the model's ``__init__``: the caller still holds the module by reference."""
  trainable = [n for n, p in source.named_parameters() if p.requires_grad]
  if trainable:
    raise ValueError(
      f"build_train(source={type(source).__name__}) holds the trainable parameter "
      f"{trainable[0]!r}: source= transforms and net= trains, so only net's parameters are "
      f"seeded, sent and aggregated. The net.* dump filter drops this one, so round 2 fails "
      f"with \"state carries no parameter 'src.{trainable[0]}'\". Move it into net=, or call "
      f"requires_grad_(False) on it if it is a fixed table."
    )


def _forward_template(bound: List[str], unwrap: bool):
  """``forward``'s two shapes: the columns its parameters name, or one cat'd feature tensor."""
  if bound:
    return _named_forward_template(bound, unwrap)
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


def _bind_forward(name: str, params: List[Tuple[str, bool]], columns: Optional[List[str]],
                  target: str) -> List[str]:
  """The column each of ``forward``'s parameters reads, by its own name.

  ``columns`` is None for a ``source()`` of your own, whose keys are not knowable here, and the
  parameter names are then taken as the column names unchecked.
  """
  resolved = [param if columns is None or param in columns else None for param, _ in params]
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
    raise ValueError(
      f"{name}.forward reads its columns by parameter name, and {param!r} matches none of "
      f"{sorted(columns or [])}. Rename the parameter, or return {param!r} from source()."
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


def _require_free_fn(kw: str, fn, shape: str, arities: Optional[Tuple[int, ...]]) -> int:
  """A caller's own hook takes no ``self``: it is a free function, the wrapper has the self."""
  taken = _free_fn_arity(kw, fn, shape, arities)
  if arities is not None and taken not in arities:
    raise _wrong_arity(kw, shape, arities, taken)
  return taken


def _free_fn_arity(kw: str, fn, shape: str, arities: Optional[Tuple[int, ...]]) -> int:
  """The same shape check without the ceiling; ``arities`` of None is one parameter or more."""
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
      f"{_arity_phrase(arities)} of them."
    )
  if len(taken) < (1 if arities is None else min(arities)):
    raise _wrong_arity(kw, shape, arities, len(taken))
  return len(taken)


def _wrong_arity(kw: str, shape: str, arities: Optional[Tuple[int, ...]], taken: int) -> ValueError:
  """The one arity complaint, so the floor and the ceiling read the same."""
  return ValueError(
    f"build_train({kw}=...) is called as '{shape}' -- {_arity_phrase(arities)} parameters -- "
    f"and the one it got takes {taken}."
  )


def _arity_phrase(arities: Optional[Tuple[int, ...]]) -> str:
  """``None`` is the unbounded shape: one parameter per dataset, of which there is no ceiling."""
  if arities is None:
    return "one or more"
  return " or ".join(str(a) for a in arities)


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


def _source_datasets(source, *, skip_self: bool = False) -> list:
  """The ``Dataset`` subclasses the source annotates, in order; ``forward`` has ``self`` first."""
  params = list(inspect.signature(source).parameters)
  if skip_self:
    params = params[1:]
  if not params:
    raise _wrong_arity("source", _SOURCE_OBJ_SHAPE if skip_self else _SOURCE_SHAPE, None, 0)
  try:
    hints = get_type_hints(source)
  except Exception as e:
    raise ValueError(
      f"build_train could not resolve the type hints of "
      f"'{getattr(source, '__name__', source)}': {e}"
    ) from e
  found = []
  other = []
  for param in params:
    hint = hints.get(param)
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
      f"'{_SOURCE_OBJ_SHAPE if skip_self else _SOURCE_SHAPE}', where MyDataset subclasses "
      f"ifed.Dataset."
    )
  if other:
    raise ValueError(
      f"build_train(source=...) declares {other}, which annotate no Dataset, and the entry "
      f"binds every parameter to a Dataset by name. Annotate them with Dataset subclasses "
      f"or drop them."
    )
  return found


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
