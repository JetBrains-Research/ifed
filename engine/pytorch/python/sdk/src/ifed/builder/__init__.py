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
  Any, Callable, Dict, Final, List, Optional, Tuple, Type, TypeVar, Union, get_type_hints,
)

import torch

from ifed.config import (
  EvalStage, FederatedModel, Flow, Optimizer, TrainEvaluate, _OptimizerBase,
  _validate_flow,
)
from ifed.builder.hooks import (
  _SOURCE_TEMPLATES, _asis, _permute, _template_dump, _template_eval, _template_forward,
  _template_load, _template_loss, _template_tensors, _template_track, _template_track_update,
)
from ifed.metrics import Metrics
from ifed.builder.strategies import FedAvg, Strategy
from ifed.task import Plan
from ifed.types import Dataset

# the net is a submodule, so dump_params() sees `net.fc1.weight`; the wire carries `fc1.weight`
_SOURCE_SHAPE = "def source(data: MyDataset) -> Rows"
_LOSS_SHAPE = "def loss(output: Output, target: Target) -> LossValue"
_EVALUATE_SHAPE = "def evaluate(output: Output, target: Target) -> Scores"
# what evaluate() may ask for past output and target
_EVALUATE_EXTRAS: Final = ("data",)

_PREFIX = "net."

# absent, as opposed to a strategy that deliberately sets the slot to None
_UNSET = object()

# the four server phases: call shape and how many arguments each is called with
_PHASES = {
  "init": ("init(dir) -> ServerState", 1),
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

SourceFn = Union[
  # def source(iris: Iris) -> Rows
  _Source1[Any],
  # def source(iris: Iris, weather: Weather) -> Rows
  _Source2[Any, Any],
  # def source(iris: Iris, weather: Weather, soil: Soil) -> Rows
  _Source3[Any, Any, Any],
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
                source: Union[SourceFn, Type[Dataset]],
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
      task returns load straight into a fresh ``net`` of the same class.
    source: A ``Dataset`` class, or ``source(self, data: MyDataset) -> Dict[str, Tensor]``
      installed as the model's own method. A class gets you ``return data.tensors()``, plus
      ``target`` defaulting to its last numeric field; write the method when you join
      datasets, rename, or compute a column, and name ``target=`` yourself. Either way
      ``source()`` builds what the net reads, so nothing else reshapes the data.
    loss: ``loss(output, target) -> Tensor``, or the same with a third ``data`` parameter for
      the rest of ``source()``'s columns. ``Loss.cross_entropy``, ``Loss.mse`` and
      ``Loss.bce`` are shipped. No ``self``: the row count and the mean loss the server
      needs are counted around the call.
    target: The schema field the loss reads, and the one field left out of the features.
      Defaults to the last numeric field when ``source`` is a ``Dataset`` class.
    features: The schema fields concatenated into the net's input, in order. Defaults to
      every numeric field except ``target``.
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
    input_dir: The directory the build reads from: it is handed to ``init(dir)``, and it is
      where the compile step stands, so a relative path in the model's ``__init__`` or in a
      callback resolves against it. Must exist. Defaults to the caller's directory, and
      ``init(dir)`` gets ``None``.
  """
  if not isinstance(net, torch.nn.Module):
    raise TypeError(f"build_train(net=...) takes an nn.Module, got {type(net).__name__}.")
  name = type(net).__name__

  # the Dataset metaclass returns a generated view class, so this marker is the only test
  from_class = getattr(source, "_ifed_dataset", False) is True
  if from_class:
    source = _install(
      "source", _template_tensors, {"_IFED_D0": source}, {"data": source},
    )
  elif not inspect.isfunction(source):
    raise TypeError(
      f"build_train(source=...) takes a plain function '{_SOURCE_SHAPE}', or a Dataset "
      f"class to get one for free, got {type(source).__name__}."
    )
  else:
    _require_free_fn("source", source, _SOURCE_SHAPE, (1, 2, 3))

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

  if features is None:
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
  if not feature_names:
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
        f"build_train(input_dir=...) is a directory handed to init(dir), so it takes a path, "
        f"got {input_dir!r}."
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
    "forward": _install("forward", _template_forward),
    "loss": _install("loss", _template_loss, {"_IFED_USER_LOSS": loss}),
    "load": _install("load", _template_load),
    "dump": _install("dump", _template_dump),
  }
  injected = {f"_IFED_D{i}": dataset for i, dataset in enumerate(datasets)}
  injected["_IFED_USER_SOURCE"] = source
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
    self.metrics = metrics
    self.features = list(feature_names)
    self.target = target
    self.prefix = _PREFIX
    self.epochs = epochs
    self.loss_data = loss_arity == 3
    self.eval_data = "data" in evaluate_extras
    self.register_buffer("rows", torch.zeros(1))
    self.register_buffer("loss_sum", torch.zeros(1))

  attributes = {
    "__init__": __init__,
    "__module__": module.__name__,
    # TorchScript reads Final off the class annotations, which is what makes these constants
    "__annotations__": {
      "features": Final[List[str]],
      "target": Final[str],
      "prefix": Final[str],
      "epochs": Final[int],
      # Final, so the templates' data-or-no-data branch folds away before TorchScript sees it
      "loss_data": Final[bool],
      "eval_data": Final[bool],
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
  if any(p.kind is p.VAR_POSITIONAL for p in taken):
    return arities[0]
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


def _source_datasets(source) -> list:
  """The ``Dataset`` subclasses ``source()`` annotates, in declaration order."""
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
      f"'{_SOURCE_SHAPE}', where MyDataset subclasses ifed.Dataset."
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
