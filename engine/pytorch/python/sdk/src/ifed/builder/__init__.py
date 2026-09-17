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
  _asis, _collect_dump_template, _collect_load_template, _collect_source_template,
  _named_forward_template, _permute, _source_template, _template_dump, _template_eval,
  _template_forward, _template_forward_first,
  _template_load, _template_loss, _template_no_loss, _template_track,
  _template_track_update,
)
from ifed.builder import local as _local
from ifed.metrics import Metrics
from ifed.builder.strategies import FedAvg, MetricAgg, Strategy
from ifed.task import Plan
from ifed.types import Dataset

_SOURCE_SHAPE = "def source(data: MyDataset) -> Rows"
# the same source(), written as a module's own method
_SOURCE_OBJ_SHAPE = "def forward(self, data: MyDataset) -> Rows"
_LOSS_SHAPE = "def loss(output: Output, target: Target) -> LossValue"
# a third parameter is the whole Rows dict source() returned, for a loss reading more columns
_LOSS_ARITIES: Final = (2, 3)
_EVALUATE_SHAPE = "def evaluate(output: Output, target: Target) -> Scores"
# build_collect's two halves: what one agent measures, and what the server makes of it
_MAP_SHAPE = "def map(raw: MyDataset) -> MyStats"
# the same map, written as a Mapper's own method
_MAP_OBJ_SHAPE = "def forward(self, raw: MyDataset) -> MyStats"
_REDUCE_SHAPE = "def reduce(states: List[MyStats]) -> MyServerState"
# the same reduce, written as a Reducer's own method
_REDUCE_OBJ_SHAPE = "def reduce(self, states: List[MyStats]) -> MyServerState"
# what evaluate() may ask for past output and target
_EVALUATE_EXTRAS: Final = ("data",)

# the net is a submodule, so dump_params() sees `net.fc1.weight`; the wire carries `fc1.weight`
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


class Mapper(torch.nn.Module):
  """The agent half of a collect round, with state: ``__init__`` holds it, ``forward`` maps.

  Subclass it and write ``forward(self, raw: MyDataset) -> MyStats``, returning the NamedTuple
  the agent sends. Whatever ``__init__`` puts on ``self`` -- a column list read off
  ``MyDataset.schema``, a vocabulary, a threshold table -- is scripted into the compiled model
  and travels to every agent, which is why this and not a free function is the shape to reach
  for: a free ``map`` cannot iterate a list constant under TorchScript, while a ``List[str]``
  set on ``self`` iterates fine.
  """


class Reducer:
  """The server half of a collect round: ``reduce`` turns the agents' stats into the state.

  Subclass it and write ``reduce(self, states: List[MyStats]) -> MyServerState``, which
  produces the final server state -- a collect round has no finalize to write after it.
  It runs on the server as plain Python, never scripted, so it may hold and use anything.
  Override ``init(self) -> MyServerState`` when the state the task uploads for round one
  cannot be derived from the annotations, which is what a bare ``torch.Tensor`` field means;
  ``reduce`` is never handed it, so it is not an accumulator to add into.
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

# def source(iris: Iris, weather: Weather) -> Rows: annotated datasets define every parameter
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
      ``register(histogram=...)`` returns a ``List[float]`` of bin counts instead of a number.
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
_METRIC_AGG = MetricAgg()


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
      ``register(avg=[...], sum=..., min=..., max=..., histogram=...)`` declares every name
      ``evaluate`` records and how each reduces, inside the agent and across them:
      ``Metrics().register(avg=["acc"], max=["worst_batch"])``. Each kind takes a plain list
      of names; ``histogram=`` maps a name to its bin boundaries, and ``weighted=False`` makes
      the call's averages count one vote per agent instead of one per row.
    strategy: The object owning the four server phases -- ``init``, ``prepare``,
      ``aggregate``, ``finalize`` -- and the agents' ``optimizer`` and ``local_epochs``.
      Defaults to ``FedAvg()``. ``FedSgd()`` is the other one shipped; for anything else
      subclass either and override the phase you want, or write a class with those four
      methods.
    input_dir: The directory the build reads from: it is where the compile step stands, so a
      relative path in the model's ``__init__``, in ``init()`` or in a callback resolves
      against it. Must exist. Defaults to the caller's directory.
  """
  caller = "build_train"
  name = _resolve_net(net, caller)
  datasets, shape, source_fn, source_obj, from_class = _resolve_source(source, net, caller)

  loss_arity = _require_free_fn("loss", loss, _LOSS_SHAPE, _LOSS_ARITIES, caller)
  evaluate = Evaluate(evaluate) if callable(evaluate) else evaluate
  if evaluate is not None and not isinstance(evaluate, Evaluate):
    raise TypeError(
      f"build_train(evaluate=...) takes Evaluate(fn, holdout=..., at=...), or a bare fn for "
      f"its defaults, got {type(evaluate).__name__}."
    )
  evaluate_extras = ()
  if evaluate is not None:
    evaluate_extras = _require_extras(
      "evaluate", evaluate.fn, _EVALUATE_SHAPE, 2, _EVALUATE_EXTRAS, caller,
    )

  target, feature_names, bound, unwrap = _resolve_columns(
    net, from_class, datasets, target, features, caller,
  )
  metrics = _resolve_metrics(metrics, evaluate is not None, caller)
  phases, optimizer, local_epochs = _resolve_training_strategy(strategy, net, caller)
  batch_size = _resolve_batch_size(batch_size, caller)
  if not isinstance(shuffle, bool):
    raise TypeError(
      f"build_train(shuffle=...) takes True or False, got {shuffle!r}; anything else reaches "
      f"the wire as bool(...), so a truthy value would shuffle after you asked it not to."
    )
  input_dir = _resolve_input_dir(input_dir, caller)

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

  methods = {
    "forward": _install("forward", _forward_template(bound, unwrap)),
    "loss": _install("loss", _template_loss, {"_IFED_USER_LOSS": loss}),
    "load": _install("load", _template_load),
    "dump": _install("dump", _template_dump),
  }
  # a fresh row order each round is only worth its cost when a holdout is drawn from it
  injected, annotations = _source_injections(
    datasets,
    _IFED_USER_SOURCE=source_fn,
    _IFED_PERMUTE=_permute if evaluate is not None else _asis,
  )
  methods["source"] = _install(
    "source", _source_template(len(datasets), shape), injected, annotations,
  )
  if evaluate is not None:
    methods["_track"] = _install(
      "_track",
      _template_track_update if hasattr(type(metrics), "update") else _template_track,
    )
    methods["evaluate"] = _install(
      "evaluate", _template_eval, {"_IFED_USER_EVALUATE": evaluate.fn},
    )

  return _assemble_net(
    flow=flow,
    caller=caller,
    name=name,
    net=net,
    methods=methods,
    datasets=datasets,
    source_obj=source_obj,
    metrics=metrics,
    target=target,
    features=feature_names,
    batch_size=batch_size,
    loss_arity=loss_arity,
    evaluate_extras=evaluate_extras,
    phases=phases,
    input_dir=input_dir,
  )


def build_evaluate(*, net: torch.nn.Module,
                   source: Union[SourceFn, Source, Type[Dataset]],
                   evaluate: EvaluateFn,
                   target: Optional[str] = None,
                   features: Optional[List[str]] = None,
                   batch_size: Optional[int] = 1024,
                   metrics: Optional[Metrics] = None,
                   strategy: Strategy = _METRIC_AGG,
                   input_dir: Union[str, "os.PathLike", None] = None) -> Plan:
  """Assemble a measuring ``Plan``: every agent scores ``net`` on its own rows, nothing trains.

  The round sends no parameters and returns none -- only the metrics ``evaluate`` records,
  pooled across the agents::

    plan = ifed.build_evaluate(
      net=MyNet(), source=Iris, evaluate=accuracy,
      metrics=ifed.Metrics().register(avg=["acc"]),
    )

  The weights being measured are the ones ``net=`` carries, baked into the compiled model, so
  load a checkpoint into it before the build to score that checkpoint. Nothing carries
  forward, so ``submit`` defaults this plan to one iteration: a second round would measure the
  same weights and its pool would replace the first round's.

  There is no ``loss=``: this flow takes no gradient, so nothing would call it and no ``loss``
  scalar is reported. ``plan.loss`` is not available either -- build the same net through
  ``build_train`` to score a loss.

  No stage schedules this round, so a score lands under the plain name ``evaluate`` returned --
  ``acc``, where ``build_train(evaluate=...)`` reports ``after_train_acc`` -- and the round's
  ``n`` is the one the accumulator counted, so ``BinaryMetrics``, ``MulticlassMetrics`` and
  ``RegressionMetrics`` report it while a plain ``Metrics()`` reports none.

  Args:
    net: The ``nn.Module`` to measure, and the plan's name. Its parameters are not sent and
      not aggregated, so every agent scores exactly these weights. Reads its columns the same
      way ``build_train``'s does -- one parameter for the ``features`` cat'd into one tensor,
      two or more for the columns their own names match.
    source: A ``Dataset`` class, a ``source(data: MyDataset) -> Rows`` function, or an
      ``ifed.Source`` instance whose ``forward`` is that function, exactly as in
      ``build_train``. No holdout is drawn: every row ``source()`` returns is scored.
    evaluate: ``evaluate(output, target) -> Scores``, plus, by name, a ``data: Rows``
      parameter for the rest of ``source()``'s columns. Required -- it is the only thing this
      round produces -- and a bare function, not ``Evaluate(...)``: ``holdout=`` and ``at=``
      belong to training. It must return the same names for every agent, every round: the
      round keeps the largest group of agents whose names match exactly and skips the rest, so
      a name emitted only when the data asks for it -- ``if hot > 0: scores['rare'] = ...`` --
      drops whichever agents did not hit that branch. Record every name unconditionally.
    target: The schema field ``evaluate`` reads, and the one field left out of the features.
      Defaults to the last numeric field when ``source`` is a ``Dataset`` class.
    features: The schema fields concatenated into the net's input, in order. Defaults to
      every numeric field except ``target``, and is refused when the net reads the columns
      by name.
    batch_size: Rows per forward pass. ``None`` is the whole dataset in one batch, which
      copies it -- the agent holds the rows twice at peak. A throughput knob here, not a
      training knob -- nothing steps an optimizer, so the batch only sets how many passes
      the round makes -- which is why the default is 1024 where ``build_train``'s is 32. It
      is a trade, not a free win: the pass takes no gradient, but 1024 rows still hold ~32x
      the activations of 32 on agent hardware you do not pick, so lower it for a net whose
      layers are wide.
    metrics: The accumulator ``evaluate`` measures into. Every name ``evaluate`` returns is
      registered on it first, which is what says how the score reduces across agents:
      ``Metrics().register(avg=['acc'])``.
    strategy: The object owning the four server phases. Defaults to ``MetricAgg()``, which pools
      the metrics and carries no parameters either way. A strategy that averages parameters --
      ``FedAvg``, ``FedSgd`` -- is not just a poor default: this round sends none, so it finds
      every agent unusable and the round fails on the server in round one.
    input_dir: The directory the build reads from. Must exist. Defaults to the caller's
      directory.
  """
  caller = "build_evaluate"
  name = _resolve_net(net, caller)
  datasets, shape, source_fn, source_obj, from_class = _resolve_source(source, net, caller)

  if isinstance(evaluate, Evaluate):
    raise TypeError(
      f"build_evaluate(evaluate=...) takes the measuring function itself, not "
      f"Evaluate(fn, holdout=..., at=...): holdout= keeps rows out of training and at= "
      f"schedules around the epochs, and this flow has neither -- every row is scored, once. "
      f"Pass the fn, or build_train(evaluate=Evaluate(...)) if you meant to train."
    )
  evaluate_extras = _require_extras(
    "evaluate", evaluate, _EVALUATE_SHAPE, 2, _EVALUATE_EXTRAS, caller,
  )

  target, feature_names, bound, unwrap = _resolve_columns(
    net, from_class, datasets, target, features, caller,
  )
  metrics = _resolve_metrics(metrics, True, caller)
  phases = _resolve_strategy(strategy, caller)
  batch_size = _resolve_batch_size(batch_size, caller)
  input_dir = _resolve_input_dir(input_dir, caller)

  flow = Flow.Evaluate()
  _validate_flow(flow)

  # no holdout to draw, so the rows reach the measurement as source() left them
  injected, annotations = _source_injections(
    datasets, _IFED_USER_SOURCE=source_fn, _IFED_PERMUTE=_asis,
  )

  methods = {
    "source": _install(
      "source", _source_template(len(datasets), shape), injected, annotations,
    ),
    "forward": _install("forward", _forward_template(bound, unwrap)),
    "loss": _install("loss", _template_no_loss),
    "_track": _install(
      "_track",
      _template_track_update if hasattr(type(metrics), "update") else _template_track,
    ),
    "evaluate": _install("evaluate", _template_eval, {"_IFED_USER_EVALUATE": evaluate}),
    "load": _install("load", _template_load),
    "dump": _install("dump", _template_dump),
  }

  return _assemble_net(
    flow=flow,
    caller=caller,
    name=name,
    net=net,
    methods=methods,
    datasets=datasets,
    source_obj=source_obj,
    metrics=metrics,
    target=target,
    features=feature_names,
    batch_size=batch_size,
    loss_arity=2,
    evaluate_extras=evaluate_extras,
    phases=phases,
    input_dir=input_dir,
  )


def build_collect(*, map: Union[Callable, Mapper], reduce: Union[Callable, Reducer],
                  input_dir: Union[str, "os.PathLike", None] = None) -> Plan:
  """Assemble a collecting ``Plan``: every agent measures its own rows, the server reduces.

  No net, no loss, no gradient. ``map`` runs once per agent over the whole dataset and returns
  a NamedTuple; ``reduce`` sees one per agent and produces the server state the task hands
  back::

    class Counts(NamedTuple):
      rows: int
      sums: Dict[str, torch.Tensor]

    def count(raw: Iris) -> Counts:
      width = raw.get_float("sepal_width").tensor()
      return Counts(rows=raw.len(), sums={"sepal_width": width.sum()})

    def total(states: List[Counts]) -> Counts:
      return Counts(
        rows=sum(s.rows for s in states),
        sums={"sepal_width": sum(s.sums["sepal_width"] for s in states)},
      )

    plan = ifed.build_collect(map=count, reduce=total)

  Args:
    map: ``map(raw: MyDataset) -> MyStats``, or an ``ifed.Mapper`` instance whose ``forward``
      is that. It is scripted and runs on the agent, so it reads the dataset through the view
      its annotation names and returns a NamedTuple of tensors and numbers. Reach for the
      ``Mapper`` instance whenever the map needs state -- a column list read off
      ``MyDataset.schema``, a vocabulary -- because a free function cannot iterate a list
      constant under TorchScript while state on ``self`` iterates fine. Its parameters never
      travel, so a ``requires_grad`` one is refused. Return aggregates: what it hands back is
      sized O(columns), not O(rows), because the server holds every agent's stats at once --
      ``reduce`` is handed the whole list, so a ``Reducer`` cannot stream them.
    reduce: ``reduce(states: List[MyStats]) -> MyServerState``, or an ``ifed.Reducer``
      instance whose ``reduce`` is that. Plain Python on the server, never scripted. What it
      returns is the final server state, the one ``task.result()`` hands back: there is no
      finalize to write after it, and saving it is the caller's own business. Each round
      stands alone -- ``reduce`` sees only the agents of the round it runs in, and its return
      replaces the state instead of being added to it, so nothing accumulates across rounds,
      which is why ``submit`` defaults this plan to one iteration. It is also the whole server
      side, and the trust boundary with it: none of the guards ``FedAvg`` and ``MetricAgg`` apply
      run here -- no non-finite value skipped, no majority key filter, no outlier weight cap,
      no ``max_skipped`` budget -- and its return is the result, so there is no next round to
      recover in. One agent sending ``inf`` reaches ``task.result()`` unless ``reduce`` checks.
      Round one starts from an empty ``MyServerState`` derived from its annotations; override
      ``Reducer.init`` to name the uploaded state yourself.
    input_dir: The directory the build reads from: a relative path in the ``Mapper``'s
      ``__init__`` or in ``Reducer.init`` resolves against it. Must exist. Defaults to the
      caller's directory.
  """
  caller = "build_collect"
  mapper = map
  datasets, shape, map_fn, map_obj, stats = _resolve_map(mapper, caller)
  reduce_fn, server_state_cls, init_fn = _resolve_reduce(reduce, stats, caller)
  input_dir = _resolve_input_dir(input_dir, caller)

  flow = Flow.Collect()
  _validate_flow(flow)

  injected, annotations = _source_injections(datasets, _IFED_USER_MAP=map_fn)

  methods = {
    "source": _install(
      "source", _collect_source_template(len(datasets), shape), injected, annotations,
    ),
    # forward, loss and evaluate stay absent keys: the collect flow refuses them by name
    "load": _install(
      "load", _collect_load_template(), {"_IFED_STATS": stats}, {"state": stats},
    ),
    "dump": _install(
      "dump", _collect_dump_template(), {"_IFED_STATS": stats}, {"return": stats},
    ),
  }

  _empty_state(stats, caller)

  def __init__(self):
    FederatedModel.__init__(self, flow=flow)
    if map_obj is not None:
      _refuse_trainable_source(map_obj, caller)
      self.src = map_obj
    self.stash = _empty_state(stats, caller)

  return _assemble(
    caller=caller,
    name=_collect_name(mapper),
    methods=methods,
    datasets=datasets,
    attributes={"__init__": __init__, "__annotations__": {"stash": stats}},
    phases=_collect_phases(stats, server_state_cls, reduce_fn, init_fn, caller),
    input_dir=input_dir,
  )


def _resolve_net(net, caller: str) -> str:
  """``net=``'s one shape, and the name it gives the plan and the generated class."""
  if not isinstance(net, torch.nn.Module):
    raise TypeError(f"{caller}(net=...) takes an nn.Module, got {type(net).__name__}.")
  return _net_name(net)


def _resolve_source(source, net, caller: str):
  """``source=``'s three shapes: a Dataset class, a written function, or a source module."""
  # the Dataset metaclass returns a generated view class, so this marker is the only test
  from_class = getattr(source, "_ifed_dataset", False) is True
  source_obj = None
  source_fn = None
  if from_class:
    datasets = (source,)
  elif isinstance(source, torch.nn.Module):
    source_obj = source
    datasets = _source_module(source_obj, net, caller)
  elif not inspect.isfunction(source):
    raise TypeError(
      f"{caller}(source=...) takes a Dataset class, a plain function '{_SOURCE_SHAPE}', or "
      f"an ifed.Source instance whose forward is that function, got {source!r}."
    )
  else:
    source_fn = source
    # shape only, no ceiling: _source_datasets reads whatever datasets the annotations name
    _free_fn_arity("source", source, _SOURCE_SHAPE, None, caller)
    datasets = _source_datasets(source, caller)
  shape = "class" if from_class else "obj" if source_obj is not None else "fn"
  return datasets, shape, source_fn, source_obj, from_class


def _source_injections(datasets, **named):
  """What the generated ``source()``'s text names: one global per dataset, plus ``named``.

  ``named`` carries the written hook and the row-order wrapper, each skipped when it is None --
  there is nothing to inject for a source object, whose ``self.src(...)`` is a submodule call.
  Returns the globals and the parameter annotations ``_install`` needs.
  """
  injected = {f"_IFED_D{i}": dataset for i, dataset in enumerate(datasets)}
  injected.update({name: fn for name, fn in named.items() if fn is not None})
  return injected, {f"d{i}": dataset for i, dataset in enumerate(datasets)}


def _resolve_columns(net, from_class: bool, datasets, target: Optional[str],
                     features: Optional[List[str]], caller: str):
  """The target column, the feature list, and what ``forward``'s own parameters read."""
  name = _net_name(net)
  schema = _field_names(datasets, tensors_only=False)
  tensor_names = _field_names(datasets, tensors_only=True)
  if target is None and from_class and tensor_names:
    target = tensor_names[-1]
  if target is None:
    raise ValueError(
      f"{caller} needs target=<field name>: the loss reads that field, and it is the one "
      f"field left out of the features. {_label(datasets)} declares {schema}. It only defaults "
      f"when source= is a Dataset class."
    )
  # a written source() can compute a column, so only the names it cannot produce are refused
  if from_class and target not in schema:
    raise ValueError(
      f"{caller}(target={target!r}) is not a field of {_label(datasets)}, whose fields "
      f"are {schema}, and source= is that class, so source() returns exactly those."
    )
  if target in schema and target not in tensor_names:
    raise ValueError(
      f"{caller}(target={target!r}) is a string field of {_label(datasets)}, and "
      f"data.tensors() does not return those, so the agent would fail looking the name up. "
      f"Declare a numeric field for the label, or compute one in source()."
    )

  if _net_takes_rows(net):
    raise ValueError(
      f"{name}.forward is annotated Dict[str, torch.Tensor], which is FederatedModel's own "
      f"contract rather than a shape {caller} fills. Name its parameters after the columns "
      f"source() returns, or write the model by hand if it has to read the rows dict itself."
    )
  unwrap = _net_returns_tuple(net, name, caller)
  net_params = _forward_params(net)
  bound: List[str] = []
  if len(net_params) == 1 and not from_class and net_params[0][0] in tensor_names:
    param = net_params[0][0]
    raise ValueError(
      f"{name}.forward's one parameter {param!r} names a field of {_label(datasets)}, and "
      f"source= is a source() of your own, whose columns {caller} cannot know -- so it "
      f"cannot tell whether {param!r} asks for the column of that name or for every feature "
      f"cat'd into one tensor, which is what a lone parameter is handed. Give the net a second "
      f"parameter and each one binds to the column of its own name, with the body free to "
      f"ignore either; or rename {param!r} if the cat'd tensor was what you meant."
    )
  known = tensor_names if from_class else None
  # A custom source hides its names, so its lone net parameter always gets the cat'd tensor.
  lone_column = len(net_params) == 1 and known is not None and net_params[0][0] in known
  if len(net_params) > 1 or lone_column:
    bound = _bind_forward(name, net_params, known, target, caller)
  if bound:
    if features is not None:
      how = f"names its columns itself: its parameters read {bound}"
      raise ValueError(
        f"{caller}(features=...) names the columns that are cat'd into the one tensor "
        f"forward reads, and {name}.forward {how}. Nothing would read features=, so drop it "
        f"and pick the columns in {name}.forward, or stop returning them from source()."
      )
    feature_names = []
  elif features is None:
    feature_names = [f for f in tensor_names if f != target]
  else:
    if not isinstance(features, (list, tuple)):
      raise TypeError(
        f"{caller}(features=...) takes a list of field names, got "
        f"{type(features).__name__}. Write features=['one_name'] even for a single field."
      )
    unknown = [f for f in features if f not in schema]
    if from_class and unknown:
      raise ValueError(
        f"{caller}(features=...) names {unknown}, which {_label(datasets)} does not "
        f"declare; its fields are {schema}. source= is that class, so source() returns "
        f"exactly those; pass a source() of your own to compute a column."
      )
    text = [f for f in features if f in schema and f not in tensor_names]
    if text:
      raise ValueError(
        f"{caller}(features=...) names {text}, which {_label(datasets)} declares as string "
        f"fields. data.tensors() does not return them, so the agent would fail looking the "
        f"name up. Declare numeric fields for them, or compute them in source()."
      )
    if target in features:
      raise ValueError(
        f"{caller}(features=...) names target={target!r} as a feature, so the net would "
        f"read the label it is asked to predict. Drop it from features=."
      )
    repeated = sorted(f for f, n in collections.Counter(features).items() if n > 1)
    if repeated:
      raise ValueError(
        f"{caller}(features=...) names {repeated} more than once, so the net would read the "
        f"same column twice instead of the field you meant. Name each field once."
      )
    feature_names = list(features)
  if not bound and not feature_names:
    empty = (
      f"{caller} resolved an empty feature list, so the net would have nothing to read: "
      f"{_label(datasets)} declares {schema}, target={target!r} is excluded, and string fields "
      f"do not reach data.tensors(). "
    )
    # a written source()'s keys are unknowable, so features= is the wrong advice for one parameter
    if not from_class and len(net_params) == 1:
      param = net_params[0][0]
      raise ValueError(
        f"{empty}{name}.forward's one parameter {param!r} cannot be bound by name either: "
        f"source= is a source() of your own, whose columns {caller} cannot know, so a lone "
        f"parameter is always the cat'd tensor. Give the net a second parameter and both bind "
        f"to the columns of their own names, with the body free to ignore either one, as long as "
        f"source() returns both. features= names float columns only: the cat'd tensor is "
        f".float(), so int64 ids would reach an nn.Embedding as floats."
      )
    raise ValueError(f"{empty}Pass features= naming numeric fields.")
  return target, feature_names, bound, unwrap


def _resolve_metrics(metrics, needs_registered: bool, caller: str):
  """The accumulator the round's own numbers land in, and the scores a written hook records."""
  if metrics is None:
    metrics = Metrics()
  elif not isinstance(metrics, Metrics):
    raise TypeError(
      f"{caller}(metrics=...) takes an ifed.Metrics -- Metrics(), BinaryMetrics(), "
      f"MulticlassMetrics(n), RegressionMetrics(), or a subclass of your own -- got "
      f"{type(metrics).__name__}."
    )
  # an accumulator with update() has its own names, so it may legitimately register none
  if needs_registered and not metrics.registered() and not hasattr(type(metrics), "update"):
    raise ValueError(
      f"{caller}(evaluate=...) records names, and every one of them is registered on "
      f"metrics= first -- that registration is what says how the score reduces across agents. "
      f"Nothing is registered on this {type(metrics).__name__}. Pass "
      f"metrics=Metrics().register(avg=['acc']), or sum=/min=/max=/histogram=."
    )
  return metrics


def _resolve_training_strategy(strategy, net, caller: str):
  """The four server phases off the strategy object, plus the three agent-side slots it owns."""
  # Keep the signature defaults descriptive without sharing their mutable state across plans.
  if strategy is _FEDAVG:
    strategy = copy.copy(strategy)
    strategy.optimizer = copy.copy(strategy.optimizer)

  # Copy before deriving a seed because one strategy instance may build several plans.
  if getattr(strategy, "seed", _UNSET) is None:
    strategy = copy.copy(strategy)
    strategy.seed = {
      name: value.detach().clone()
      for name, value in net.named_parameters() if value.requires_grad
    }

  optimizer = getattr(strategy, "optimizer", _UNSET)
  optimizer = Optimizer.Sgd() if optimizer is _UNSET else optimizer
  local_epochs = getattr(strategy, "local_epochs", 1)

  if optimizer is not None and not isinstance(optimizer, _OptimizerBase):
    raise TypeError(
      f"strategy.optimizer takes an Optimizer instance like Optimizer.Sgd(lr=0.01), got "
      f"{optimizer!r}. None is FedSGD, as everywhere else in the SDK -- agents send raw "
      f"gradients -- which is what FedSgd sets."
    )
  return _resolve_strategy(strategy, caller), optimizer, local_epochs


def _resolve_strategy(strategy, caller: str):
  """Resolve and validate the four server phase callbacks."""
  if strategy is _METRIC_AGG:
    strategy = copy.copy(strategy)
  phases = {}
  for phase, (shape, arity) in _PHASES.items():
    fn = getattr(strategy, phase, None)
    if not callable(fn):
      raise ValueError(
        f"{caller}(strategy={type(strategy).__name__}) has no callable {phase}(); a strategy "
        f"owns all four server phases -- init, prepare, aggregate and finalize. Subclass "
        f"FedAvg or FedSgd and override the one you want to change."
      )
    phases[phase] = fn
    _require_phase_arity(phase, fn, shape, arity)
  _require_agent_state_annotation(phases["aggregate"])

  return phases


def _resolve_batch_size(batch_size, caller: str) -> Optional[int]:
  """Rows per forward pass, or ``None`` for the whole dataset in one batch."""
  # bool is an int, and 0 or a negative reach the wire as one full batch, same as None
  if batch_size is not None and (isinstance(batch_size, bool)
                                 or not isinstance(batch_size, int) or batch_size < 1):
    raise TypeError(
      f"{caller}(batch_size=...) takes a positive int or None for one full batch, got "
      f"{batch_size!r}."
    )
  return batch_size


def _resolve_input_dir(input_dir, caller: str):
  """Where the build reads its files from, resolved to an absolute directory that exists."""
  if input_dir is None:
    return None
  if not isinstance(input_dir, (str, os.PathLike)):
    raise TypeError(
      f"{caller}(input_dir=...) is the directory the build reads its files from, so it "
      f"takes a path, got {input_dir!r}."
    )
  input_dir = os.path.realpath(os.fspath(input_dir))
  if not os.path.isdir(input_dir):
    raise ValueError(
      f"{caller}(input_dir={input_dir!r}) is not a directory. It is where the build reads "
      f"its files, so it has to exist before the plan is built."
    )
  return input_dir


def _resolve_map(mapper, caller: str):
  """``map=``'s two shapes: a written function, or a ``Mapper`` whose ``forward`` is one."""
  if isinstance(mapper, torch.nn.Module):
    datasets, stats = _mapper_module(mapper, caller)
    return datasets, "obj", None, mapper, stats
  if not inspect.isfunction(mapper):
    raise TypeError(
      f"{caller}(map=...) takes a plain function '{_MAP_SHAPE}', or an ifed.Mapper instance "
      f"whose forward is that function, got {mapper!r}."
    )
  # shape only, no ceiling: _source_datasets reads whatever datasets the annotations name
  _free_fn_arity("map", mapper, _MAP_SHAPE, None, caller)
  datasets = _source_datasets(mapper, caller, kw="map", shape=_MAP_SHAPE)
  stats = _state_return(mapper, "map", _MAP_SHAPE, caller)
  return datasets, "fn", mapper, None, stats


def _mapper_module(mapper: torch.nn.Module, caller: str):
  """The datasets and the stats class a ``Mapper``'s ``forward`` annotates, once it passes."""
  label = type(mapper).__name__
  if isinstance(mapper, torch.jit.ScriptModule):
    raise TypeError(
      f"{caller}(map=...) takes an unscripted ifed.Mapper and got a scripted or traced module. "
      f"The datasets and the stats class are read off its forward annotations, which a "
      f"ScriptModule no longer carries. Pass the module itself -- {caller} scripts it."
    )
  if not isinstance(mapper, Mapper):
    raise TypeError(
      f"{caller}(map=...) takes a module that subclasses ifed.Mapper, and {label} subclasses "
      f"nn.Module directly. ifed.Mapper is what marks a module as the agent's map: its forward "
      f"is called once per round over the whole dataset, and everything it holds is scripted "
      f"into the compiled model. Write 'class {label}(ifed.Mapper)'."
    )
  if type(mapper).forward is torch.nn.Module.forward:
    raise ValueError(
      f"{label} subclasses ifed.Mapper and defines no forward, and forward is the method "
      f"{caller} calls as the map -- the name on the class is forward, not map. Write "
      f"'{_MAP_OBJ_SHAPE}' on it."
    )
  _refuse_trainable_source(mapper, caller)
  forward = type(mapper).forward
  datasets = _source_datasets(forward, caller, skip_self=True, kw="map", shape=_MAP_OBJ_SHAPE)
  return datasets, _state_return(forward, "map", _MAP_OBJ_SHAPE, caller)


def _resolve_reduce(reduce, stats, caller: str):
  """``reduce=``'s two shapes, the server state it returns, and the state round one starts from."""
  if isinstance(reduce, Reducer):
    label = type(reduce).__name__
    if not callable(getattr(type(reduce), "reduce", None)):
      raise ValueError(
        f"{label} subclasses ifed.Reducer and defines no reduce, and reduce is the method "
        f"{caller} calls to turn the agents' stats into the server state. Write "
        f"'{_REDUCE_OBJ_SHAPE}' on it."
      )
    fn, shape = reduce.reduce, _REDUCE_OBJ_SHAPE
  elif not inspect.isfunction(reduce):
    raise TypeError(
      f"{caller}(reduce=...) takes a plain function '{_REDUCE_SHAPE}', or an ifed.Reducer "
      f"instance whose reduce is that function, got {reduce!r}."
    )
  else:
    fn, shape = reduce, _REDUCE_SHAPE
  _require_free_fn("reduce", fn, shape, (1,), caller)
  _reduce_states(fn, stats, shape, caller)
  server_state_cls = _state_return(fn, "reduce", shape, caller)

  init = getattr(reduce, "init", None) if isinstance(reduce, Reducer) else None
  if init is not None:
    if not callable(init):
      raise TypeError(
        f"{type(reduce).__name__}.init is what names the state round one starts from, so it "
        f"takes a method 'def init(self) -> {server_state_cls.__name__}', got {init!r}."
      )
    _require_phase_arity("init", init, _PHASES["init"][0], 0)
    return fn, server_state_cls, init
  empty = _empty_state(server_state_cls, caller, server_state=True)

  def init_empty():
    return copy.deepcopy(empty)

  init_empty.__annotations__ = {"return": server_state_cls}
  return fn, server_state_cls, init_empty


def _reduce_states(fn, stats, shape: str, caller: str) -> None:
  """``reduce``'s parameter carries what the agents send, so it names the map's own return."""
  hints = _hints(fn, "reduce", caller)
  name = list(inspect.signature(fn).parameters)[0]
  hint = hints.get(name)
  args = get_args(hint) if get_origin(hint) is list else ()
  if not args:
    raise ValueError(
      f"{caller} decodes each agent's state from reduce()'s own annotation, so its parameter "
      f"takes 'List[{stats.__name__}]'; {name!r} is annotated {_type_label(hint)}. Write "
      f"'{shape}'."
    )
  if args[0] is not stats:
    raise ValueError(
      f"{caller}(reduce=...) reads 'List[{_type_label(args[0])}]' and map= returns "
      f"{stats.__name__}, so the agents would send one class and the server decode another. "
      f"Annotate reduce()'s parameter 'List[{stats.__name__}]'."
    )


def _state_return(fn, kw: str, shape: str, caller: str) -> type:
  """The NamedTuple a hook returns: the class the wire codec and the round are typed by."""
  returned = _hints(fn, kw, caller).get("return")
  if not _is_namedtuple(returned):
    raise ValueError(
      f"{caller}({kw}=...) is called as '{shape}', and the class it returns is the one the "
      f"round carries, so it is annotated with a NamedTuple -- that shape is what the codec "
      f"rebuilds an instance from. This one returns {_type_label(returned)}. Write "
      f"'class MyState(NamedTuple): ...' and annotate the return with it."
    )
  return returned


def _hints(fn, kw: str, caller: str) -> dict:
  try:
    return get_type_hints(fn)
  except Exception as e:
    raise ValueError(
      f"{caller}({kw}=...) could not resolve the type hints of "
      f"'{getattr(fn, '__qualname__', fn)}': {e}"
    ) from e


def _is_namedtuple(cls) -> bool:
  return isinstance(cls, type) and issubclass(cls, tuple) and hasattr(cls, "_fields")


def _type_label(hint) -> str:
  return getattr(hint, "__name__", None) or str(hint).replace("typing.", "")


def _collect_name(mapper) -> str:
  """The plan's name, and the generated class's: the Mapper's class or the map's own name."""
  if isinstance(mapper, torch.nn.Module):
    return type(mapper).__name__
  return mapper.__name__


def _collect_phases(stats, server_state_cls, reduce_fn, init, caller: str) -> dict:
  """A collect round's four phases: the agents map, ``reduce`` is the whole server side."""

  def prepare(server_state):
    # an empty MyStats, not the server state: load()'s annotation types the wire codec
    return _empty_state(stats, caller), server_state

  def finalize(aggr_state, inter_state):
    return aggr_state

  # read by the adapters to decode each state off disk, so they carry the classes themselves
  prepare.__annotations__ = {
    "server_state": server_state_cls, "return": Tuple[stats, server_state_cls],
  }
  finalize.__annotations__ = {
    "aggr_state": server_state_cls,
    "inter_state": server_state_cls,
    "return": server_state_cls,
  }
  return {"init": init, "prepare": prepare, "aggregate": reduce_fn, "finalize": finalize}


# what an empty field is, by the annotation that names it
_EMPTY_SCALARS = {bool: False, int: 0, float: 0.0, str: ""}

# Optional[X] is spelled two ways, and get_origin gives a different one for each
_UNION_ORIGINS = (Union, types.UnionType)


def _empty_state(cls, caller: str, *, server_state: bool = False):
  """The empty instance of a state class, derived one field at a time off its annotations.

  ``server_state`` is the class ``reduce`` returns, whose empty instance is the state round one
  really starts from; without it this is the agents' stats class, which nothing reads empty.
  """
  try:
    hints = get_type_hints(cls)
  except Exception as e:
    raise ValueError(
      f"{caller} starts the round from an empty {cls.__name__} and could not resolve its "
      f"annotations: {e}"
    ) from e
  return cls(*[
    _empty_value(cls, field, hints.get(field), caller, server_state) for field in cls._fields
  ])


def _empty_value(cls, field: str, hint, caller: str, server_state: bool):
  origin = get_origin(hint)
  if origin is dict:
    return {}
  if origin is list:
    return []
  if origin in _UNION_ORIGINS and type(None) in get_args(hint):
    return None
  if isinstance(hint, type) and hint in _EMPTY_SCALARS:
    return _EMPTY_SCALARS[hint]
  if _is_namedtuple(hint):
    return _empty_state(hint, caller, server_state=server_state)
  # nothing reads the stash before map= fills it, so an empty tensor needs no shape there
  if hint is torch.Tensor and not server_state:
    return torch.zeros(0)
  if hint is torch.Tensor:
    why = "an empty tensor is a shape, and nothing here can pick the shape you meant"
  else:
    why = "nothing here can say what an empty one is"
  more = ""
  if server_state:
    more = (
      f" A server-state field has one more way out: 'def init(self) -> {cls.__name__}' on an "
      f"ifed.Reducer names the starting value yourself."
    )
  raise ValueError(
    f"{caller} starts the round from an empty {cls.__name__} and cannot derive one for "
    f"{field!r}, which is annotated {_type_label(hint)}: {why}. Declare the field "
    f"Optional[{_type_label(hint)}], which is None until the first round fills it, or a "
    f"Dict[...], List[...], int, float, bool or str.{more}"
  )


def _assemble_net(*, flow, caller: str, name: str, net, methods: dict, datasets, source_obj,
                  metrics, target: str, features: List[str], batch_size: Optional[int],
                  loss_arity: int, evaluate_extras: tuple,
                  phases: dict, input_dir) -> Plan:
  """Assemble the model state used by training and evaluation."""
  trains = isinstance(flow, Flow.Train)

  def __init__(self):
    FederatedModel.__init__(self, flow=flow, batch_size=batch_size)
    self.net = net
    if source_obj is not None:
      _refuse_trainable_source(source_obj, caller)
      self.src = source_obj
    self.metrics = metrics
    self.features = list(features)
    self.target = target
    self.prefix = _PREFIX
    self.eval_data = "data" in evaluate_extras
    self.from_obj = source_obj is not None
    self.trains = trains
    if trains:
      self.loss_data = loss_arity == 3
      self.register_buffer("rows", torch.zeros(1))
      self.register_buffer("loss_sum", torch.zeros(1))
      self.register_buffer("seen", torch.zeros(1))

  annotations = {
    "features": Final[List[str]],
    # Final, so each name is a constant the dict lookup in forward compiles against
    "target": Final[str],
    "prefix": Final[str],
    # Final, so the templates' data-or-no-data branch folds away before TorchScript sees it
    "eval_data": Final[bool],
    "from_obj": Final[bool],
    "trains": Final[bool],
  }
  if trains:
    annotations["loss_data"] = Final[bool]

  attributes = {
    "__init__": __init__,
    # Plan.init_state reaches the baked round-one weights without instantiating the model.
    "_ifed_net": net,
    # TorchScript reads Final off the class annotations, which is what makes these constants
    "__annotations__": annotations,
  }
  # plan.loss runs the plan's own forward and loss, and only a training flow has both
  if trains:
    attributes["_ifed_local"] = _local.Spec(datasets=tuple(datasets), batch_size=batch_size)
    attributes["_ifed_loss"] = classmethod(_local.loss)
  return _assemble(
    caller=caller, name=name, methods=methods, datasets=datasets, attributes=attributes,
    phases=phases, input_dir=input_dir,
  )


def _assemble(*, caller: str, name: str, methods: dict, datasets, attributes: dict,
              phases: dict, input_dir) -> Plan:
  """Create the generated model class and attach its server callbacks to a plan."""
  module = _new_module(name)
  attributes = {
    "__module__": module.__name__,
    "_ifed_caller": caller,
    "_ifed_datasets": tuple(datasets),
    **attributes,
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
    input_dir=input_dir,
  )


def _source_module(source: torch.nn.Module, net: Optional[torch.nn.Module], caller: str) -> list:
  """The datasets a source module's ``forward`` annotates, once the module itself passes."""
  label = type(source).__name__
  if source is net:
    raise ValueError(
      f"{caller} got the same {label} as net= and source=, and the two have different jobs: "
      f"net= is trained and its parameters travel to the agents and back every round, while "
      f"source= only turns a dataset into columns and is baked into the model. Pass source= a "
      f"module of its own, a 'def source(data: MyDataset) -> Rows' function, or the Dataset "
      f"class to get one for free."
    )
  if isinstance(source, torch.jit.ScriptModule):
    raise TypeError(
      f"{caller}(source=...) takes an unscripted ifed.Source and got a scripted or traced "
      f"module. source()'s datasets are read off its forward annotations, which a ScriptModule "
      f"no longer carries, and a trace could never have run on a Dataset view in the first "
      f"place. Pass the module itself -- {caller} scripts it. Only net= takes a traced "
      f"module."
    )
  if not isinstance(source, Source):
    raise TypeError(
      f"{caller}(source=...) takes a module that subclasses ifed.Source, and {label} "
      f"subclasses nn.Module directly. ifed.Source is what marks a module as the transform "
      f"rather than the net: its forward is called as source(), its state is baked into the "
      f"compiled model, and its parameters never travel. Write 'class {label}(ifed.Source)'."
    )
  if type(source).forward is torch.nn.Module.forward:
    raise ValueError(
      f"{label} subclasses ifed.Source and defines no forward, and forward is the method "
      f"{caller} calls as source() -- the name on the class is forward, not source. Write "
      f"'def forward(self, data: MyDataset) -> Dict[str, torch.Tensor]' on it."
    )
  _refuse_trainable_source(source, caller)
  forward = type(source).forward
  datasets = _source_datasets(forward, caller, skip_self=True)
  returned = get_type_hints(forward).get("return")
  if get_origin(returned) is not dict or get_args(returned) != (str, torch.Tensor):
    raise ValueError(
      f"{label}.forward is what {caller} calls as source(), so it is annotated "
      f"'-> Dict[str, torch.Tensor]' -- one tensor per column, the ifed.Rows alias -- and this "
      f"one is not. Write 'def forward(self, data: MyDataset) -> Dict[str, torch.Tensor]'."
    )
  return datasets


def _refuse_trainable_source(source: torch.nn.Module, caller: str) -> None:
  """Checked again in the model's ``__init__``: the caller still holds the module by reference."""
  trainable = [n for n, p in source.named_parameters() if p.requires_grad]
  if not trainable:
    return
  name = trainable[0]
  kw = "map" if caller == "build_collect" else "source"
  tail = (
    "so this one is baked into model.pt, shipped to every agent and then never trained and "
    "never aggregated. Drop it, or call requires_grad_(False) on it if it is a fixed table."
  )
  if caller == "build_collect":
    why = "a collect round takes no gradient and carries no parameters either way, " + tail
  elif caller == "build_evaluate":
    why = "a measuring round takes no gradient and sends no parameters, " + tail
  else:
    why = (
      f"source= transforms and net= trains, so only net's parameters are seeded, sent and "
      f"aggregated. The net.* dump filter drops this one, so round 2 fails with \"state "
      f"carries no parameter 'src.{name}'\". Move it into net=, or call "
      f"requires_grad_(False) on it if it is a fixed table."
    )
  raise ValueError(
    f"{caller}({kw}={type(source).__name__}) holds the trainable parameter {name!r}: {why}"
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


def _net_returns_tuple(net, name: str, caller: str) -> bool:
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
    f"{name}.forward returns {returned}, and {caller} reads either one tensor or the first "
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
                  target: str, caller: str) -> List[str]:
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
      f"which do. {caller} fills the parameters in order and cannot skip one, so move the "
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


def _require_free_fn(kw: str, fn, shape: str, arities: Optional[Tuple[int, ...]],
                     caller: str) -> int:
  """A caller's own hook takes no ``self``: it is a free function, the wrapper has the self."""
  taken = _free_fn_arity(kw, fn, shape, arities, caller)
  if arities is not None and taken not in arities:
    raise _wrong_arity(kw, shape, arities, taken, caller)
  return taken


def _free_fn_arity(kw: str, fn, shape: str, arities: Optional[Tuple[int, ...]],
                   caller: str) -> int:
  """The same shape check without the ceiling; ``arities`` of None is one parameter or more."""
  if not callable(fn):
    raise TypeError(f"{caller}({kw}=...) takes a function '{shape}', got {fn!r}.")
  if isinstance(fn, staticmethod):
    fn = fn.__func__
  try:
    signature = inspect.signature(fn)
    params = list(signature.parameters.values())
  except (TypeError, ValueError):
    raise TypeError(
      f"{caller}({kw}=...) takes a plain function '{shape}', and the signature of "
      f"{fn!r} could not be read."
    ) from None
  if params and params[0].name == "self":
    raise ValueError(
      f"{caller}({kw}=...) is called as '{shape}' and takes no self: it is a plain "
      f"function, not a method of the model. Drop the self parameter."
    )
  taken = [p for p in params if p.kind in (p.POSITIONAL_ONLY, p.POSITIONAL_OR_KEYWORD)]
  star = next((p for p in params if p.kind is p.VAR_POSITIONAL), None)
  if star is not None:
    raise ValueError(
      f"{caller}({kw}=...) is called as '{shape}', and the one it got takes *{star.name}, "
      f"which does not say how many arguments it wants -- so write the parameters out, "
      f"{_arity_phrase(arities)} of them."
    )
  if len(taken) < (1 if arities is None else min(arities)):
    raise _wrong_arity(kw, shape, arities, len(taken), caller)
  _require_positional_call(f"{caller}({kw}=...)", signature, len(taken), shape)
  return len(taken)


def _require_positional_call(what: str, signature: inspect.Signature, arity: int,
                             shape: str) -> None:
  try:
    signature.bind(*([None] * arity))
  except TypeError as error:
    raise ValueError(
      f"{what} is called as '{shape}' with {arity} positional arguments: {error}. "
      f"Use the shown positional signature."
    ) from None


def _wrong_arity(kw: str, shape: str, arities: Optional[Tuple[int, ...]], taken: int,
                 caller: str) -> ValueError:
  """The one arity complaint, so the floor and the ceiling read the same."""
  return ValueError(
    f"{caller}({kw}=...) is called as '{shape}' -- {_arity_phrase(arities)} parameters -- "
    f"and the one it got takes {taken}."
  )


def _arity_phrase(arities: Optional[Tuple[int, ...]]) -> str:
  """``None`` is the unbounded shape: one parameter per dataset, of which there is no ceiling."""
  if arities is None:
    return "one or more"
  return " or ".join(str(a) for a in arities)


def _require_extras(kw: str, fn, shape: str, fixed: int, allowed: Tuple[str, ...],
                    caller: str) -> tuple:
  """The parameters past the fixed ones are opt-ins, taken by name so their order is free."""
  _require_free_fn(kw, fn, shape, tuple(range(fixed, fixed + len(allowed) + 1)), caller)
  if isinstance(fn, staticmethod):
    fn = fn.__func__
  extras = [p.name for p in inspect.signature(fn).parameters.values()][fixed:]
  unknown = [name for name in extras if name not in allowed]
  if unknown:
    raise ValueError(
      f"{caller}({kw}=...) is called as '{shape}', and past its first {fixed} parameters it "
      f"only fills ones named {', '.join(allowed)} -- {', '.join(unknown)} would never be "
      f"filled. Rename the parameter, or drop it."
    )
  if len(set(extras)) != len(extras):
    raise ValueError(f"{caller}({kw}=...) names {extras} and one of those twice.")
  _require_positional_call(f"{caller}({kw}=...)", inspect.signature(fn), fixed + len(extras), shape)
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
    signature = inspect.signature(fn)
  except (TypeError, ValueError):
    return
  _require_positional_call(f"the {phase} phase", signature, arity, shape)


def _new_module(name: str) -> types.ModuleType:
  """One module per build: the entry renders ``class Entry(<module>.<name>)``."""
  module = types.ModuleType("_ifed_built_" + name + "_" + str(next(_builds)))
  # a fabricated path would make the module look sourceless to inspect and to cloudpickle
  module.__file__ = __file__
  sys.modules[module.__name__] = module
  return module


def _source_datasets(source, caller: str, *, skip_self: bool = False, kw: str = "source",
                     shape: Optional[str] = None) -> list:
  """The ``Dataset`` subclasses the source annotates, in order; ``forward`` has ``self`` first."""
  if shape is None:
    shape = _SOURCE_OBJ_SHAPE if skip_self else _SOURCE_SHAPE
  signature = inspect.signature(source)
  if skip_self:
    signature = signature.replace(parameters=list(signature.parameters.values())[1:])
  params = list(signature.parameters)
  if not params:
    raise _wrong_arity(kw, shape, None, 0, caller)
  _require_positional_call(f"{caller}({kw}=...)", signature, len(params), shape)
  try:
    hints = get_type_hints(source)
  except Exception as e:
    raise ValueError(
      f"{caller} could not resolve the type hints of "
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
        f"{caller}({kw}=...) annotates {hint.__name__} twice. Datasets are bound by class "
        f"name, so declare {hint.__name__} once and read every field off that parameter."
      )
    found.append(hint)
  if not found:
    raise ValueError(
      f"{caller} reads the dataset off {kw}()'s annotation and "
      f"'{getattr(source, '__name__', source)}' annotates none. Write it as "
      f"'{shape}', where MyDataset subclasses ifed.Dataset."
    )
  if other:
    raise ValueError(
      f"{caller}({kw}=...) declares {other}, which annotate no Dataset, and the entry "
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
