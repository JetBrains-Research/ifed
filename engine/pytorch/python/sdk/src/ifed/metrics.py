import math
import numbers
import re
import statistics
import warnings
from typing import Dict, List, NamedTuple, Optional, Tuple, Union

import torch
import torch.nn as nn

from ifed.config import EvalContext


_SUFFIXES = ("_avg", "_sum", "_min", "_max")

# every prefix _stage_prefix can emit, including the empty stage-0 one
_STAGE_PREFIX_RE = re.compile(r"(before_train_|after_train_|after_epoch_(\d+_)?)?")

# bounds on agent-controlled text in aggregation error messages
_MAX_REPORTED_KEYS = 10
_MAX_KEY_CHARS = 64
_MAX_REPORTED_BUNDLES = 10

# how far over the round's own median weight one agent may weigh before it is an outlier
_WEIGHT_OUTLIER_FACTOR = 1e6


class MetricsBundle(NamedTuple):
  scalars: Dict[str, float]
  histograms: Dict[str, List[float]]
  # Optional/None default keeps 2-arg construction valid and is TorchScript-inferrable (empty-dict default is not)
  histogram_edges: Optional[Dict[str, List[float]]] = None
  avg_weights: Optional[Dict[str, float]] = None

  def __add__(self, other: "MetricsBundle") -> "MetricsBundle":
    # a shared key means two different quantities spell one name; overwriting loses one silently
    dup = sorted(
      (self.scalars.keys() & other.scalars.keys())
      | (self.histograms.keys() & other.histograms.keys())
    )
    if dup:
      shown = ", ".join(f"'{k[:_MAX_KEY_CHARS]}'" for k in dup[:_MAX_REPORTED_KEYS])
      extra = f" (+{len(dup) - _MAX_REPORTED_KEYS} more)" if len(dup) > _MAX_REPORTED_KEYS else ""
      raise ValueError(f"MetricsBundle merge would overwrite {shown}{extra}")
    return MetricsBundle(
      {**self.scalars, **other.scalars},
      {**self.histograms, **other.histograms},
      {**(self.histogram_edges or {}), **(other.histogram_edges or {})},
      {**(self.avg_weights or {}), **(other.avg_weights or {})},
    )

  def scalar(self, name: str, at: str = "after_train",
             epoch: Optional[int] = None) -> float:
    """One score, by the name it was tracked under, before or after the reduction suffix."""
    return self._one(self.scalars, "scalar", _prefix_of(at, epoch), name)

  def before_train(self, name: str) -> float:
    return self.scalar(name, "before_train")

  def after_epoch(self, name: str, epoch: int) -> float:
    return self.scalar(name, "after_epoch", epoch)

  def after_train(self, name: str) -> float:
    return self.scalar(name, "after_train")

  def overall(self, name: str) -> float:
    """A number for the round itself rather than one evaluation stage: ``n``, ``loss``."""
    return self.scalar(name, "overall")

  def histogram(self, name: str, at: str = "after_train",
                epoch: Optional[int] = None) -> List[float]:
    """One bin-count vector, added up across agents."""
    return self._one(self.histograms, "histogram", _prefix_of(at, epoch), name)

  def edges(self, name: str, at: str = "after_train",
            epoch: Optional[int] = None) -> Optional[List[float]]:
    """The bin boundaries recorded with a histogram, or None if none were."""
    return (self.histogram_edges or {}).get(_prefix_of(at, epoch) + name)

  def names(self, at: str = "after_train",
            epoch: Optional[int] = None) -> List[str]:
    """Every scalar name reported for one stage, without its prefix or reduction suffix."""
    return self._names(self.scalars, _prefix_of(at, epoch))

  def histogram_names(self, at: str = "after_train",
                      epoch: Optional[int] = None) -> List[str]:
    return self._names(self.histograms, _prefix_of(at, epoch))

  @staticmethod
  def _names(source: dict, prefix: str) -> List[str]:
    out = []
    for key in source:
      if not key.startswith(prefix):
        continue
      rest = key[len(prefix):]
      # a longer prefix owns the key: 'loss' is the round's, not 'after_train_loss' with prefix ''
      if _STAGE_PREFIX_RE.match(rest).end() > 0:
        continue
      out.append(_strip_suffix(rest))
    return sorted(dict.fromkeys(out))

  def _one(self, source: dict, kind: str, prefix: str, name: str):
    key = prefix + name
    if key in source:
      return source[key]
    for suffix in _SUFFIXES:
      if key + suffix in source:
        return source[key + suffix]
    known = ", ".join(self._names(source, prefix)) or "nothing"
    where = f"'{prefix}'" if prefix else "the round itself"
    raise KeyError(f"no {kind} '{name}' under {where}; reported there: {known}")


# the stages a bundle can be read at, and the key prefix each one wrote under
_STAGE_PREFIXES = {
  "overall": "",
  "before_train": "before_train_",
  "after_epoch": "after_epoch_",
  "after_train": "after_train_",
}


def _prefix_of(at: str, epoch: Optional[int]) -> str:
  if at not in _STAGE_PREFIXES:
    raise ValueError(f"'{at}' is not a stage; pass one of {', '.join(_STAGE_PREFIXES)}")
  if epoch is None:
    if at == "after_epoch":
      raise ValueError(
        "reading 'after_epoch' needs the epoch it happened in: one key is written per epoch "
        "(after_epoch_<n>_), so pass epoch=0 for the first one"
      )
    return _STAGE_PREFIXES[at]
  if at != "after_epoch":
    raise ValueError(f"epoch= only picks an epoch of 'after_epoch', not '{at}'")
  # mirrors _stage_prefix: a negative epoch is the stage tracked without an epoch number
  return f"after_epoch_{epoch}_" if epoch >= 0 else "after_epoch_"


def _strip_suffix(key: str) -> str:
  for suffix in _SUFFIXES:
    if key.endswith(suffix):
      return key[: -len(suffix)]
  return key


def _stage_prefix(ctx: EvalContext) -> str:
  if ctx.stage == 1:
    return "before_train_"
  elif ctx.stage == 2:
    if ctx.epoch >= 0:
      return "after_epoch_" + str(ctx.epoch) + "_"
    return "after_epoch_"
  elif ctx.stage == 4:
    return "after_train_"
  return ""


class Metrics(nn.Module):
  """Generic TorchScript-compatible metrics accumulator with ``track_avg``/``track_sum``/``track_min``/``track_max``."""
  _sums: Dict[str, float]
  _counts: Dict[str, float]
  _mins: Dict[str, float]
  _maxs: Dict[str, float]
  _histograms: Dict[str, List[float]]
  _histogram_edges: Dict[str, List[float]]
  _reserved: Dict[str, bool]
  _reduce: Dict[str, str]
  _reduce_edges: Dict[str, List[float]]

  def __init__(self):
    super().__init__()
    self._sums: Dict[str, float] = {}
    self._counts: Dict[str, float] = {}
    self._mins: Dict[str, float] = {}
    self._maxs: Dict[str, float] = {}
    self._histograms: Dict[str, List[float]] = {}
    self._histogram_edges: Dict[str, List[float]] = {}
    self._reserved: Dict[str, bool] = {}
    self._reduce: Dict[str, str] = {}
    self._reduce_edges: Dict[str, List[float]] = {}

  def _register(self, reductions: Dict[str, str], names: tuple, how: str,
                shown: str = "") -> None:
    kind = shown if shown else how
    for name in names:
      if not isinstance(name, str):
        raise TypeError(f"register({kind}=...) takes metric names, got {type(name).__name__}")
      self._validate_name(name)
      if name in reductions and reductions[name] != how:
        raise ValueError(
          "metric name '" + name + "' is already registered as '" + reductions[name]
          + "'; one name reduces one way, or the agents disagree and aggregation fails"
        )
      reductions[name] = how

  def _edges(self, name: str, edges) -> List[float]:
    if not isinstance(edges, (list, tuple)):
      raise TypeError(
        f"register(histogram={{{name!r}: ...}}) takes the len(counts) + 1 bin boundaries as a "
        f"list of numbers, got {type(edges).__name__}."
      )
    return [float(edge) for edge in edges]

  def _names(self, how: str, given) -> tuple:
    """One kind's metric names, which is a plain list: an option belongs to the call, not a name."""
    if isinstance(given, str):
      raise TypeError(
        f"register({how}=...) takes the names as a list, not one string: pass [{given!r}]."
      )
    if not isinstance(given, (list, tuple)):
      raise TypeError(
        f"register({how}=...) takes a plain list of metric names, got {type(given).__name__}."
      )
    if not given:
      raise ValueError(f"register({how}=...) takes at least one metric name, got an empty one.")
    return tuple(given)

  def _bins(self, given) -> list:
    """``histogram=``'s ``(name, edges)`` pairs; a name alone counts bins without an axis."""
    if isinstance(given, str):
      raise TypeError(
        f"register(histogram=...) takes the names as a list, not one string: pass [{given!r}]."
      )
    out = []
    if isinstance(given, dict):
      for name in given:
        out.append((name, given[name]))
    elif isinstance(given, (list, tuple)):
      for name in given:
        out.append((name, None))
    else:
      raise TypeError(
        f"register(histogram=...) takes a dict of name to its bin boundaries, or a list of names "
        f"to count bins with no axis, got {type(given).__name__}."
      )
    if not out:
      raise ValueError("register(histogram=...) takes at least one metric name, got an empty one.")
    return out

  def register(self, *, avg=None, sum=None, min=None, max=None, histogram=None,
               weighted: bool = True) -> "Metrics":
    """Register every name ``evaluate()`` returns, under the way it reduces across agents.

    ``avg``, ``sum``, ``min`` and ``max`` take a plain list of names. ``histogram`` maps a name
    to the ``len(counts) + 1`` bin boundaries its score counts into --
    ``histogram={"latency": [0.0, 0.5, 1.0]}`` -- and a plain list of names counts the bins with
    no axis behind them.

    ``weighted`` says how the call's ``avg`` names pool, since only an average carries a weight:
    ``True``, the default, weights every score by the rows behind it, so the mean is exact over
    the population; ``False`` gives every call and every agent one vote. It covers the whole
    call, so a plan wanting both registers twice:
    ``register(avg=["acc"]).register(avg=["balance"], weighted=False)``.
    """
    kinds = [("avg", avg), ("sum", sum), ("min", min), ("max", max)]
    if histogram is None and all(given is None for _, given in kinds):
      raise ValueError(
        "register() takes at least one of avg=, sum=, min=, max= -- each a list of metric names "
        "-- or histogram=, a dict of name to its bin boundaries."
      )
    if not isinstance(weighted, bool):
      raise TypeError(
        f"register(weighted=...) says whether this call's avg= names weight an agent by the rows "
        f"behind it, so it takes True or False, got {weighted!r}."
      )
    if not weighted and avg is None:
      raise TypeError(
        "register(weighted=False) says how this call's avg= names pool and it registers none: "
        "only an average carries a weight, since sums add, extremes compare and bin counts add."
      )
    reductions = dict(self._reduce)
    boundaries = dict(self._reduce_edges)
    for how, given in kinds:
      if given is None:
        continue
      if how == "avg" and not weighted:
        self._register(reductions, self._names(how, given), "avg_unweighted", shown="avg")
      else:
        self._register(reductions, self._names(how, given), how)
    if histogram is not None:
      for name, edges in self._bins(histogram):
        self._register(reductions, (name,), "histogram")
        if edges is not None:
          boundaries[name] = self._edges(name, edges)
    self._reduce = reductions
    self._reduce_edges = boundaries
    return self

  @torch.jit.unused
  def _register_required(self, definitions: Dict[str, str]) -> None:
    for declared in (self.metric_schema(), self._reduce):
      for name, reduction in definitions.items():
        existing = declared.get(name, reduction)
        if existing != reduction:
          raise ValueError(
            f"Training requires metric '{name}' to use '{reduction}', but it is declared as "
            f"'{existing}'. Use a different name for the evaluation metric."
          )
    self._reduce.update(definitions)

  def registered(self) -> List[str]:
    """The names ``track`` accepts, which is what ``evaluate()`` is allowed to return."""
    out: List[str] = []
    for name in self._reduce:
      out.append(name)
    return out

  @torch.jit.unused
  def metric_schema(self) -> Dict[str, Union[str, Tuple[float, ...], None]]:
    """Build-time metric definitions: scalar reductions, histogram edges, or None for axis-free bins."""
    schema = {}
    for name, reduction in self._reduce.items():
      if reduction == "histogram":
        schema[name] = tuple(self._reduce_edges[name]) if name in self._reduce_edges else None
      else:
        schema[name] = "avg" if reduction == "avg_unweighted" else reduction
    return schema

  def track(self, name: str, value: Union[float, int, List[float]], ctx: EvalContext,
            weight: float = 1.0) -> None:
    """Record one score -- a number, or bin counts for a histogram -- under the reduction it was registered with."""
    if name not in self._reduce:
      known = ""
      for other in self._reduce:
        known = known + " " + other
      raise ValueError(
        "metric '" + name + "' is not registered, so there is no way to know whether it "
        + "averages, sums, keeps an extreme or fills a histogram. Call "
        + "metrics.register(avg=['" + name + "']) -- or sum=/min=/max=/histogram= -- before "
        + "building the plan. Registered:" + known
      )
    how = self._reduce[name]
    if isinstance(value, list):
      if how != "histogram":
        raise ValueError(
          "metric '" + name + "' is registered as '" + how + "', so it takes one number, not a "
          + "list; register(histogram=['" + name + "']) to collect bin counts instead"
        )
      edges: Optional[List[float]] = None
      if name in self._reduce_edges:
        edges = self._reduce_edges[name]
      self._validate_name(name)
      self._add_histogram(name, value, ctx, edges)
      return
    if how == "histogram":
      raise ValueError(
        "metric '" + name + "' is registered as a histogram, so it takes a list of bin counts, "
        + "not one number"
      )
    score = float(value)
    if how == "avg":
      self.track_avg(name, score, ctx, weight)
    elif how == "avg_unweighted":
      self.track_avg(name, score, ctx, 1.0)
    elif how == "sum":
      if ctx.stage != 0:
        self._validate_name(name)
      self._add_sum(name, score, ctx)
    elif how == "min":
      self.track_min(name, score, ctx)
    else:
      self.track_max(name, score, ctx)

  def _validate_name(self, name: str) -> None:
    # both cases build a key another track_* call already owns, and the two merge silently
    if name.startswith("before_train_") or name.startswith("after_train_") or name.startswith("after_epoch_"):
      raise ValueError(
        "metric name '" + name + "' must not start with a stage prefix "
        "(before_train_, after_train_, after_epoch_); the EvalContext supplies it"
      )
    if name in self._reserved:
      raise ValueError(
        "metric name '" + name + "' is reserved by this accumulator's update(); pick another name"
      )

  def track_avg(self, name: str, value: float, ctx: EvalContext, weight: float = 1.0) -> None:
    self._validate_name(name)
    # weight - weight is nan for +/-inf, so this rejects non-finite weights without math
    if weight != weight or weight - weight != 0.0 or weight < 0.0:
      raise ValueError("track_avg weight must be finite and non-negative for metric " + name)
    key = _stage_prefix(ctx) + name + "_avg"
    if key in self._sums:
      self._sums[key] = self._sums[key] + value * weight
      self._counts[key] = self._counts[key] + weight
    else:
      self._sums[key] = value * weight
      self._counts[key] = weight

  def _add_sum(self, name: str, value: float, ctx: EvalContext) -> None:
    # unvalidated: builtin update() legitimately writes its own reserved names
    key = _stage_prefix(ctx) + name + "_sum"
    if key in self._sums:
      self._sums[key] = self._sums[key] + value
    else:
      self._sums[key] = value

  def track_sum(self, name: str, value: float, ctx: EvalContext) -> None:
    self._validate_name(name)
    self._add_sum(name, value, ctx)

  def track_min(self, name: str, value: float, ctx: EvalContext) -> None:
    self._validate_name(name)
    key = _stage_prefix(ctx) + name + "_min"
    if key in self._mins:
      if value < self._mins[key]:
        self._mins[key] = value
    else:
      self._mins[key] = value

  def track_max(self, name: str, value: float, ctx: EvalContext) -> None:
    self._validate_name(name)
    key = _stage_prefix(ctx) + name + "_max"
    if key in self._maxs:
      if value > self._maxs[key]:
        self._maxs[key] = value
    else:
      self._maxs[key] = value

  def _add_histogram(self, name: str, values: List[float], ctx: EvalContext, edges: Optional[List[float]] = None) -> None:
    # unvalidated: builtin update() legitimately writes its own reserved names
    key = _stage_prefix(ctx) + name
    if key in self._histograms:
      acc = self._histograms[key]
      if len(acc) != len(values):
        raise ValueError("track_histogram length mismatch for key " + key)
      for i in range(len(values)):
        acc[i] = acc[i] + values[i]
    else:
      copy: List[float] = []
      for i in range(len(values)):
        copy.append(values[i])
      self._histograms[key] = copy
    if edges is not None and key not in self._histogram_edges:
      edge_copy: List[float] = []
      for i in range(len(edges)):
        edge_copy.append(edges[i])
      self._histogram_edges[key] = edge_copy

  def track_histogram(self, name: str, values: List[float], ctx: EvalContext, edges: Optional[List[float]] = None) -> None:
    self._validate_name(name)
    self._add_histogram(name, values, ctx, edges)


  def _collect_tracked(self, out: Dict[str, float]) -> None:
    for key in self._sums:
      if key in self._counts:
        # a zero or non-finite total weight would silently poison the pooled value (1.0 / 0.0 is inf under TorchScript)
        denom = self._counts[key]
        if denom == 0.0 or denom != denom or denom - denom != 0.0:
          out[key] = 0.0
        else:
          out[key] = self._sums[key] / denom
      else:
        out[key] = self._sums[key]
    for key in self._mins:
      out[key] = self._mins[key]
    for key in self._maxs:
      out[key] = self._maxs[key]

  def collect(self) -> MetricsBundle:
    scalars: Dict[str, float] = {}
    self._collect_tracked(scalars)
    histograms: Dict[str, List[float]] = {}
    for key in self._histograms:
      src = self._histograms[key]
      copy: List[float] = []
      for i in range(len(src)):
        copy.append(src[i])
      histograms[key] = copy
    histogram_edges: Dict[str, List[float]] = {}
    for key in self._histogram_edges:
      src_edges = self._histogram_edges[key]
      edge_copy: List[float] = []
      for i in range(len(src_edges)):
        edge_copy.append(src_edges[i])
      histogram_edges[key] = edge_copy
    avg_weights: Dict[str, float] = {}
    for key in self._counts:
      avg_weights[key] = self._counts[key]
    return MetricsBundle(
      scalars=scalars,
      histograms=histograms,
      histogram_edges=histogram_edges,
      avg_weights=avg_weights,
    )


class BinaryMetrics(Metrics):
  """Binary classification metrics: confusion matrix via ``update()`` plus generic tracking from ``Metrics``.

  With ``auc_bins > 0``, ``update()`` also tracks per-stage ``roc_pos``/``roc_neg``
  histograms over ``sigmoid(logit)`` (one ``List[float]`` each), summed
  element-wise across agents. Default ``auc_bins=0`` tracks only the confusion matrix.
  """
  _sums: Dict[str, float]
  _counts: Dict[str, float]
  _mins: Dict[str, float]
  _maxs: Dict[str, float]
  _histograms: Dict[str, List[float]]
  _histogram_edges: Dict[str, List[float]]
  _reserved: Dict[str, bool]
  _reduce: Dict[str, str]
  _reduce_edges: Dict[str, List[float]]
  auc_bins: int

  def __init__(self, threshold: float = 0.0, auc_bins: int = 0):
    super().__init__()
    self.threshold = threshold
    self.auc_bins = auc_bins
    # roc_* stay reserved even at auc_bins=0 so flipping auc_bins never changes which names are legal
    self._reserved: Dict[str, bool] = {
      "n": True, "tp": True, "fp": True, "tn": True, "fn": True,
      "roc_pos": True, "roc_neg": True,
    }

  @torch.jit.unused
  def metric_schema(self) -> Dict[str, Union[str, Tuple[float, ...], None]]:
    schema = super().metric_schema()
    schema.update({name: "sum" for name in ("n", "tp", "fp", "tn", "fn")})
    if self.auc_bins > 0:
      edges = tuple(self._auc_edges())
      schema.update(roc_pos=edges, roc_neg=edges)
    return schema

  def _auc_edges(self) -> List[float]:
    edges: List[float] = []
    for j in range(self.auc_bins + 1):
      edges.append(float(j) / float(self.auc_bins))
    return edges

  def update(self, logits: torch.Tensor, targets: torch.Tensor, ctx: EvalContext) -> None:
    pred = (logits > self.threshold).float()
    n = float(targets.numel())
    self._add_sum("n", n, ctx)
    self._add_sum("tp", float(((pred == 1) & (targets == 1)).sum().item()), ctx)
    self._add_sum("fp", float(((pred == 1) & (targets == 0)).sum().item()), ctx)
    self._add_sum("tn", float(((pred == 0) & (targets == 0)).sum().item()), ctx)
    self._add_sum("fn", float(((pred == 0) & (targets == 1)).sum().item()), ctx)
    if self.auc_bins > 0:
      probs = torch.sigmoid(logits).flatten()
      targ = targets.flatten()
      edges = self._auc_edges()
      boundaries = torch.tensor(edges[1:-1], dtype=probs.dtype, device=probs.device)
      bins = torch.searchsorted(boundaries, probs, right=True)
      valid = probs == probs
      weights = torch.stack(((targ > 0.5) & valid, (targ <= 0.5) & valid)).to(torch.int64)
      counts = torch.zeros((2, self.auc_bins), dtype=torch.int64, device=probs.device)
      counts.scatter_add_(1, bins.expand_as(weights), weights)
      values: List[List[int]] = counts.cpu().tolist()
      pos_counts = [float(value) for value in values[0]]
      neg_counts = [float(value) for value in values[1]]
      self._add_histogram("roc_pos", pos_counts, ctx, edges)
      self._add_histogram("roc_neg", neg_counts, ctx, edges)


class MulticlassMetrics(Metrics):
  """Multiclass classification metrics: per-class TP/FP/FN via ``update()`` plus generic tracking from ``Metrics``."""
  _sums: Dict[str, float]
  _counts: Dict[str, float]
  _mins: Dict[str, float]
  _maxs: Dict[str, float]
  _histograms: Dict[str, List[float]]
  _histogram_edges: Dict[str, List[float]]
  _reserved: Dict[str, bool]
  _reduce: Dict[str, str]
  _reduce_edges: Dict[str, List[float]]

  def __init__(self, num_classes: int):
    super().__init__()
    self.num_classes = num_classes
    reserved: Dict[str, bool] = {"n": True, "correct": True}
    for c in range(num_classes):
      reserved["tp_" + str(c)] = True
      reserved["fp_" + str(c)] = True
      reserved["fn_" + str(c)] = True
    self._reserved: Dict[str, bool] = reserved

  @torch.jit.unused
  def metric_schema(self) -> Dict[str, Union[str, Tuple[float, ...], None]]:
    schema = super().metric_schema()
    schema.update(n="sum", correct="sum")
    for c in range(self.num_classes):
      schema.update({f"{name}_{c}": "sum" for name in ("tp", "fp", "fn")})
    return schema

  def update(self, logits: torch.Tensor, targets: torch.Tensor, ctx: EvalContext) -> None:
    pred = logits.argmax(dim=1)
    if pred.shape != targets.shape:
      raise ValueError(
        "MulticlassMetrics targets shape " + str(list(targets.shape)) +
        " does not match prediction shape " + str(list(pred.shape)) +
        ". Provide one class index per prediction; logits [N, C] require targets [N].")
    n = float(targets.numel())
    pred = pred.flatten()
    truth = targets.flatten()
    target_ids = truth.to(torch.int64)
    classes = max(self.num_classes, 0)
    # The last bucket holds labels outside the configured class range.
    target_ids = torch.where(
      (truth == target_ids) & (truth >= 0) & (truth < classes), target_ids, classes)
    pred_ids = pred.clamp_max(classes)
    indices = torch.stack((pred_ids, target_ids, pred_ids))
    ones = torch.ones_like(pred)
    weights = torch.stack((ones, ones, (pred == truth).to(torch.int64)))
    counts = torch.zeros((3, classes + 1), dtype=torch.int64, device=pred.device)
    counts.scatter_add_(1, indices, weights)
    values: List[List[int]] = counts.cpu().tolist()
    self._add_sum("n", n, ctx)
    self._add_sum("correct", float(sum(values[2])), ctx)
    for c in range(self.num_classes):
      tp = values[2][c]
      self._add_sum("tp_" + str(c), float(tp), ctx)
      self._add_sum("fp_" + str(c), float(values[0][c] - tp), ctx)
      self._add_sum("fn_" + str(c), float(values[1][c] - tp), ctx)


class RegressionMetrics(Metrics):
  """Regression metrics: squared/absolute error via ``update()`` plus generic tracking from ``Metrics``."""
  _sums: Dict[str, float]
  _counts: Dict[str, float]
  _mins: Dict[str, float]
  _maxs: Dict[str, float]
  _histograms: Dict[str, List[float]]
  _histogram_edges: Dict[str, List[float]]
  _reserved: Dict[str, bool]
  _reduce: Dict[str, str]
  _reduce_edges: Dict[str, List[float]]

  def __init__(self):
    super().__init__()
    self._reserved: Dict[str, bool] = {
      "n": True, "se": True, "ae": True, "target_sum": True, "target_sq_sum": True,
    }

  @torch.jit.unused
  def metric_schema(self) -> Dict[str, Union[str, Tuple[float, ...], None]]:
    schema = super().metric_schema()
    schema.update({name: "sum" for name in ("n", "se", "ae", "target_sum", "target_sq_sum")})
    return schema

  def update(self, predictions: torch.Tensor, targets: torch.Tensor, ctx: EvalContext) -> None:
    diff = predictions - targets
    n = float(targets.numel())
    self._add_sum("n", n, ctx)
    self._add_sum("se", float((diff ** 2).sum().item()), ctx)
    self._add_sum("ae", float(diff.abs().sum().item()), ctx)
    self._add_sum("target_sum", float(targets.sum().item()), ctx)
    self._add_sum("target_sq_sum", float((targets ** 2).sum().item()), ctx)


def _precision_recall_f1(tp: float, fp: float, fn: float) -> tuple[float, float, float]:
  precision = tp / (tp + fp) if (tp + fp) > 0 else 0.0
  recall = tp / (tp + fn) if (tp + fn) > 0 else 0.0
  f1 = 2 * precision * recall / (precision + recall) if (precision + recall) > 0 else 0.0
  return precision, recall, f1


def _prefixes_with(metrics: dict[str, float], marker: str) -> list[str]:
  # Prefixes keep their trailing '_' ("after_train_") so the unprefixed stage-0
  # group (EvalStage.NONE, Flow.Evaluate) is just "" and joins the same way.
  # Only what _stage_prefix can emit counts, so a user key like "train_n" is not a group.
  return sorted({
    p
    for k in metrics if k == marker or k.endswith("_" + marker)
    for p in (k[: -len(marker)],) if _STAGE_PREFIX_RE.fullmatch(p)
  })


def _sweep(pos: list[float], neg: list[float]):
  # Cumulative confusion sweep over the pooled per-bin histogram, high→low.
  total_pos, total_neg = sum(pos), sum(neg)
  tp = fp = 0.0
  for k in range(len(pos) - 1, -1, -1):
    tp += pos[k]
    fp += neg[k]
    tpr = tp / total_pos if total_pos else 0.0
    fpr = fp / total_neg if total_neg else 0.0
    yield k, tp, fp, tpr, fpr


def _roc_auc(pos: list[float], neg: list[float]) -> float:
  # Trapezoidal ROC AUC over the pooled per-bin histogram, threshold sweeping high→low.
  if sum(pos) == 0.0 or sum(neg) == 0.0:
    return 0.0
  prev_fpr, prev_tpr, auc = 0.0, 0.0, 0.0
  for _, _, _, tpr, fpr in _sweep(pos, neg):
    auc += (fpr - prev_fpr) * (tpr + prev_tpr) / 2.0
    prev_fpr, prev_tpr = fpr, tpr
  return auc


def _pr_auc(pos: list[float], neg: list[float]) -> float:
  # Average precision over the pooled per-bin histogram, threshold sweeping high→low.
  if sum(pos) == 0.0 or sum(neg) == 0.0:
    return 0.0
  prev_recall, ap = 0.0, 0.0
  for _, tp, fp, recall, _ in _sweep(pos, neg):
    if tp + fp == 0.0:
      continue
    precision = tp / (tp + fp)
    ap += (recall - prev_recall) * precision
    prev_recall = recall
  return ap


def _prob_to_logit(p: float) -> float:
  p = min(max(p, 1e-6), 1.0 - 1e-6)
  return math.log(p / (1.0 - p))


def _threshold_at_tpr(
    pos: list[float], neg: list[float], target_tpr: float,
) -> Optional[tuple[float, float, float]]:
  # Highest sigmoid-prob threshold whose pooled TPR still clears target_tpr, swept
  # high→low over the per-bin histogram. Returns (threshold_logit, tpr, fpr); the
  # logit plugs straight back into BinaryMetrics(threshold=...). None when no positives.
  bins = len(pos)
  if sum(pos) == 0.0:
    return None
  for k, _, _, tpr, fpr in _sweep(pos, neg):
    if tpr >= target_tpr:
      return _prob_to_logit(float(k) / bins), tpr, fpr
  return _prob_to_logit(0.0), 1.0, 1.0


def classification_metrics(
    bundle: MetricsBundle, target_tpr: Optional[float] = None,
) -> MetricsBundle:
  scalars = bundle.scalars
  result: Dict[str, float] = {}
  for prefix in _prefixes_with(scalars, "n"):
    n = scalars.get(prefix + "n", 0.0)
    # a bare n with no confusion counts is a FedAvg weight base, not a metric group
    if n == 0.0 or not any(prefix + k in scalars for k in ("tp", "fp", "tn", "fn")):
      continue
    tp = scalars.get(prefix + "tp", 0.0)
    fp = scalars.get(prefix + "fp", 0.0)
    tn = scalars.get(prefix + "tn", 0.0)
    fn = scalars.get(prefix + "fn", 0.0)
    precision, recall, f1 = _precision_recall_f1(tp, fp, fn)
    result[prefix + "accuracy"] = (tp + tn) / n
    result[prefix + "precision"] = precision
    result[prefix + "recall"] = recall
    result[prefix + "f1"] = f1
    result[prefix + "fpr"] = fp / (fp + tn) if (fp + tn) > 0 else 0.0
    result[prefix + "fnr"] = fn / (fn + tp) if (fn + tp) > 0 else 0.0
    result[prefix + "tnr"] = tn / (tn + fp) if (tn + fp) > 0 else 0.0
    pos = bundle.histograms.get(prefix + "roc_pos")
    neg = bundle.histograms.get(prefix + "roc_neg")
    if pos is not None and neg is not None and len(pos) == len(neg) and len(pos) > 0:
      result[prefix + "roc_auc"] = _roc_auc(pos, neg)
      result[prefix + "pr_auc"] = _pr_auc(pos, neg)
      if target_tpr is not None:
        op = _threshold_at_tpr(pos, neg, target_tpr)
        if op is not None:
          result[prefix + "tuned_threshold"] = op[0]
          result[prefix + "tuned_tpr"] = op[1]
          result[prefix + "tuned_fpr"] = op[2]
  return MetricsBundle(scalars=result, histograms={}, histogram_edges={})


def multiclass_metrics(bundle: MetricsBundle, num_classes: int) -> MetricsBundle:
  scalars = bundle.scalars
  result: Dict[str, float] = {}
  for prefix in _prefixes_with(scalars, "n"):
    n = scalars.get(prefix + "n", 0.0)
    if n == 0.0 or prefix + "correct" not in scalars:
      continue
    correct = scalars.get(prefix + "correct", 0.0)
    result[prefix + "accuracy"] = correct / n
    prec_sum, rec_sum, f1_sum = 0.0, 0.0, 0.0
    valid = 0
    for c in range(num_classes):
      tp = scalars.get(prefix + "tp_" + str(c), 0.0)
      fp = scalars.get(prefix + "fp_" + str(c), 0.0)
      fn = scalars.get(prefix + "fn_" + str(c), 0.0)
      precision, recall, f1 = _precision_recall_f1(tp, fp, fn)
      result[prefix + "precision_" + str(c)] = precision
      result[prefix + "recall_" + str(c)] = recall
      result[prefix + "f1_" + str(c)] = f1
      if (tp + fp + fn) > 0:
        prec_sum += precision
        rec_sum += recall
        f1_sum += f1
        valid += 1
    if valid > 0:
      result[prefix + "macro_precision"] = prec_sum / valid
      result[prefix + "macro_recall"] = rec_sum / valid
      result[prefix + "macro_f1"] = f1_sum / valid
  return MetricsBundle(scalars=result, histograms={}, histogram_edges={})


def regression_metrics(bundle: MetricsBundle) -> MetricsBundle:
  scalars = bundle.scalars
  result: Dict[str, float] = {}
  for prefix in _prefixes_with(scalars, "n"):
    n = scalars.get(prefix + "n", 0.0)
    if n == 0.0 or not any(prefix + k in scalars for k in ("se", "ae")):
      continue
    se = scalars.get(prefix + "se", 0.0)
    ae = scalars.get(prefix + "ae", 0.0)
    target_sum = scalars.get(prefix + "target_sum", 0.0)
    target_sq_sum = scalars.get(prefix + "target_sq_sum", 0.0)
    result[prefix + "mse"] = se / n
    result[prefix + "mae"] = ae / n
    ss_tot = target_sq_sum - target_sum ** 2 / n
    result[prefix + "r2"] = 1.0 - se / ss_tot if ss_tot > 0 else 0.0
  return MetricsBundle(scalars=result, histograms={}, histogram_edges={})


def _weight_n_base(base_names: dict[str, str]) -> str:
  # Prefer the round's _sum count, then the latest epoch, then the other evaluation stages.
  keys = {base for base, suffix in base_names.items() if suffix == "_sum"}
  epochs = sorted(
    (int(k[len("after_epoch_"):-len("_n")]), k)
    for k in keys
    if k.startswith("after_epoch_") and k.endswith("_n")
    and k[len("after_epoch_"):-len("_n")].isdigit()
  )
  ladder = (
    "n", "after_train_n", *(key for _, key in reversed(epochs)),
    "after_epoch_n", "before_train_n",
  )
  for base in ladder:
    if base in keys:
      return base
  return ""


def _bundle_preview(indices: list[int]) -> str:
  shown = indices[:_MAX_REPORTED_BUNDLES]
  if len(indices) > len(shown):
    return f"{shown} (+{len(indices) - len(shown)} more)"
  return str(shown)


def _require_uniform_keys(key_sets: list[set[str]], section: str) -> set[str]:
  if not key_sets:
    return set()
  union: set[str] = set().union(*key_sets)
  common: set[str] = set.intersection(*key_sets)
  if union == common:
    return union
  divergent = sorted(union - common)
  # Keys come straight from an agent bundle, unvalidated, and land in an operator-facing message.
  details = [
    f"'{key[:_MAX_KEY_CHARS]}' extra in bundles "
    f"{_bundle_preview([i for i, keys in enumerate(key_sets) if key in keys])}, "
    f"missing from bundles {_bundle_preview([i for i, keys in enumerate(key_sets) if key not in keys])}"
    for key in divergent[:_MAX_REPORTED_KEYS]
  ]
  if len(divergent) > _MAX_REPORTED_KEYS:
    details.append(f"(+{len(divergent) - _MAX_REPORTED_KEYS} more keys)")
  raise ValueError(f"Agent bundle {section} key sets differ: " + "; ".join(details))


def _pooled_avg(key: str, metrics_list: list[MetricsBundle]) -> float:
  # A bundle shipping no weight for the key votes with 1.0, which is the equal-weight mean.
  weights = []
  for i, m in enumerate(metrics_list):
    weight = (m.avg_weights or {}).get(key, 1.0)
    if not math.isfinite(weight) or weight < 0.0:
      raise ValueError(
        f"Agent bundle {i} reported a non-finite or negative avg weight {weight} "
        f"for '{key[:_MAX_KEY_CHARS]}'"
      )
    weights.append(weight)
  largest = max(weights, default=0.0)
  if largest == 0.0:
    return 0.0
  scaled = [weight / largest for weight in weights]
  total = math.fsum(scaled)
  return math.fsum(m.scalars[key] * (weight / total)
                   for m, weight in zip(metrics_list, scaled) if weight > 0.0)


def _metric_weight_outliers(metrics_list: list[MetricsBundle], candidates: list[int]) -> dict[int, str]:
  keys = sorted({key for i in candidates for key in metrics_list[i].scalars if key.endswith("_avg")})
  skipped: dict[int, str] = {}
  for key in keys:
    weights = {
      i: (metrics_list[i].avg_weights or {}).get(key, 1.0)
      for i in candidates if key in metrics_list[i].scalars
    }
    cap = _weight_cap([weight for weight in weights.values() if math.isfinite(weight) and weight > 0.0])
    for i, weight in weights.items():
      if math.isfinite(weight) and weight > cap:
        skipped.setdefault(i, f"has an avg weight far over the round's median "
                              f"for '{key[:_MAX_KEY_CHARS]}' ({weight} over {cap})")
  return skipped


def _metric_type_problem(bundle: MetricsBundle) -> Optional[str]:
  if not isinstance(bundle, MetricsBundle):
    return "reported no MetricsBundle"
  sections = (
    (bundle.scalars, "scalar", False),
    (bundle.histograms, "histogram counts", True),
    ({} if bundle.avg_weights is None else bundle.avg_weights, "avg weight", False),
    ({} if bundle.histogram_edges is None else bundle.histogram_edges, "histogram boundaries", True),
  )
  for section, label, vector in sections:
    if not isinstance(section, dict):
      return f"reported {label} data that is not a dictionary"
    for key, value in section.items():
      if not isinstance(key, str):
        return f"reported a {label} name that is not a string"
      if vector and not isinstance(value, list):
        return f"reported {label} '{key[:_MAX_KEY_CHARS]}' that is not a list"
      values = value if vector else [value]
      if any(isinstance(item, bool) or not isinstance(item, numbers.Real) or not _numeric(item)
             for item in values):
        return f"reported {label} '{key[:_MAX_KEY_CHARS]}' that contains a non-numeric value"
  return None


def _histogram_problem(bundle: MetricsBundle, expected: Optional[dict] = None) -> Optional[str]:
  expected = expected or {}
  for key, counts in bundle.histograms.items():
    edges = (bundle.histogram_edges or {}).get(key)
    label = f"histogram '{key[:_MAX_KEY_CHARS]}'"
    if edges is not None:
      if len(edges) != len(counts) + 1:
        return f"reported {label} boundaries with the wrong length"
      if any(not _numeric(edge) or not math.isfinite(edge) for edge in edges):
        return f"reported {label} boundaries that are not finite numbers"
      if any(left >= right for left, right in zip(edges, edges[1:])):
        return f"reported {label} boundaries that are not strictly increasing"
    name = key[_STAGE_PREFIX_RE.match(key).end():]
    if expected and name not in expected:
      return f"reported histogram '{key[:_MAX_KEY_CHARS]}' not declared in the plan"
    if name in expected:
      if isinstance(expected[name], str):
        return f"reported {label} for a declared scalar"
      actual = None if edges is None else tuple(edges)
      if actual != expected[name]:
        return f"reported {label} boundaries different from the plan"
  return None


def _metric_schema_problem(bundle: MetricsBundle, expected: Optional[dict]) -> Optional[str]:
  problem = _histogram_problem(bundle, expected)
  if problem:
    return problem
  expected = expected or {}
  for key in bundle.scalars:
    if not key.endswith(_SUFFIXES):
      return (
        f"reported scalar '{key[:_MAX_KEY_CHARS]}' without a reduction suffix; "
        "scalar inputs must end in _sum, _avg, _min, or _max. "
        "Use Metrics.track_*() and collect(), or specify a reduction explicitly "
        "(for example, n_sum and loss_avg)."
      )
    raw = key[_STAGE_PREFIX_RE.match(key).end():]
    name, reduction = raw, None
    for suffix in _SUFFIXES:
      if raw.endswith(suffix):
        name, reduction = raw[:-len(suffix)], suffix[1:]
        break
    if name not in expected and raw in expected:
      name, reduction = raw, None
    if expected and name not in expected and (name != "n" or reduction != "sum"):
      return f"reported scalar '{key[:_MAX_KEY_CHARS]}' not declared in the plan"
    if name in expected and (not isinstance(expected[name], str) or reduction != expected[name]):
      return f"reported scalar '{key[:_MAX_KEY_CHARS]}' with a reduction different from the plan"
  for key in bundle.avg_weights or {}:
    if key not in bundle.scalars or not key.endswith("_avg"):
      return f"reported an avg weight without an averaged scalar '{key[:_MAX_KEY_CHARS]}'"
  for key in bundle.histogram_edges or {}:
    if key not in bundle.histograms:
      return f"reported boundaries without a histogram '{key[:_MAX_KEY_CHARS]}'"
  return None


def _histogram_schema(bundle: MetricsBundle) -> tuple:
  edges = bundle.histogram_edges or {}
  return tuple((key, tuple(edges[key]) if key in edges else None) for key in sorted(bundle.histograms))


def _bundle_keys(metrics: MetricsBundle) -> tuple:
  return (
    tuple(sorted(metrics.scalars)),
    tuple(sorted((key, len(value)) for key, value in metrics.histograms.items())),
    tuple(sorted(metrics.avg_weights or {})),
    _histogram_schema(metrics),
  )


def _metric_contributors(metrics_list: list[MetricsBundle], who: str, metric_schema=None) -> Tuple[List[int], Dict[int, str]]:
  """One agent's metrics must not fail the round either, so its whole result is skipped."""
  skipped: Dict[int, str] = {}
  groups: Dict[tuple, List[int]] = {}
  candidates: list[int] = []
  for i, metrics in enumerate(metrics_list):
    type_problem = _metric_type_problem(metrics)
    if type_problem:
      skipped[i] = type_problem
      continue
    weights = metrics.avg_weights or {}
    bad = {k: w for k, w in weights.items() if not math.isfinite(w) or w < 0.0}
    bad_scalars = [key for key, value in metrics.scalars.items() if not math.isfinite(value)]
    bad_histograms = [
      key for key, values in metrics.histograms.items()
      if any(not math.isfinite(value) for value in values)
    ]
    try:
      n = float(metrics.overall("n"))
    except KeyError:
      n = None
    schema_problem = _metric_schema_problem(metrics, metric_schema)
    if bad:
      skipped[i] = f"reported an avg weight that cannot pool ({bad})"
    elif n is not None and not math.isfinite(n):
      skipped[i] = f"reported an 'n' that is not finite ({n})"
    elif n is not None and n < 0.0:
      skipped[i] = f"reported a negative 'n' ({n})"
    elif bad_scalars:
      skipped[i] = f"reported scalar metrics that are not finite: {bad_scalars}"
    elif bad_histograms:
      skipped[i] = f"reported histogram counts that are not finite: {bad_histograms}"
    elif schema_problem:
      skipped[i] = schema_problem
    else:
      candidates.append(i)

  skipped.update(_metric_weight_outliers(metrics_list, candidates))
  for i in candidates:
    if i not in skipped:
      groups.setdefault(_bundle_keys(metrics_list[i]), []).append(i)

  ranked = sorted(groups.values(), key=len, reverse=True)
  kept = ranked[0] if ranked else []
  if len(ranked) > 1 and len(ranked[0]) == len(ranked[1]):
    kept = sorted(i for group in ranked if len(group) == len(ranked[0]) for i in group)
  kept_set = set(kept)
  for group in ranked:
    for i in group:
      if i not in kept_set:
        if _histogram_schema(metrics_list[i]) != _histogram_schema(metrics_list[kept[0]]):
          skipped[i] = "off the majority histogram boundaries"
        else:
          skipped[i] = "off the majority metric keys"

  if not kept:
    raise ValueError(
      f"{who} has no agent metrics it can pool: of the {len(metrics_list)} agents "
      f"in this round none reported a bundle the round could merge, as {skipped}."
    )
  return kept, skipped


def aggregate_metrics(
    metrics_list: list[MetricsBundle],
) -> tuple[MetricsBundle, list[float]]:
  """Pool agent metrics whose scalar keys end in _sum, _avg, _min, or _max.

  Use Metrics.track_*() and collect(), or supply keys such as n_sum and
  loss_avg manually. A missing scalar suffix skips the entire bundle with a
  RuntimeWarning and an aligned zero weight; no valid bundles raises ValueError.
  Built-in strategies apply the same validation to metrics and parameters.
  Histograms are summed and need no suffix. Output scalar keys have their
  suffixes stripped: aggregated and derived metrics are results, not inputs
  to another call to this helper.
  """
  total = len(metrics_list)
  if total == 0:
    return _reduce_metrics([])
  kept, skipped = _metric_contributors(metrics_list, "aggregate_metrics")
  if skipped:
    _report_skips("aggregate_metrics", total, kept, skipped, stacklevel=3)
  bundle, weights = _reduce_metrics([metrics_list[i] for i in kept])
  aligned_weights = [0.0] * total
  for i, weight in zip(kept, weights):
    aligned_weights[i] = weight
  return bundle, aligned_weights


def _compatible_metric_keys(metrics_list: list[MetricsBundle]) -> tuple[set[str], list[str]]:
  if not metrics_list:
    return set(), []
  scalar_sets = [set(m.scalars) for m in metrics_list]
  histogram_sets = [set(m.histograms) for m in metrics_list]
  scalars = set.intersection(*scalar_sets)
  for key in list(scalars):
    if key.endswith("_avg") and len({key in (m.avg_weights or {}) for m in metrics_list}) > 1:
      scalars.remove(key)
  histograms = []
  for key in sorted(set.intersection(*histogram_sets)):
    signatures = {
      (len(m.histograms[key]), tuple((m.histogram_edges or {})[key])
       if key in (m.histogram_edges or {}) else None)
      for m in metrics_list
    }
    if len(signatures) == 1:
      histograms.append(key)
  dropped = sorted((set.union(*scalar_sets) - scalars) | (set.union(*histogram_sets) - set(histograms)))
  if dropped and not scalars and not histograms:
    _require_uniform_keys(scalar_sets, "scalar")
    _require_uniform_keys(histogram_sets, "histogram")
    raise ValueError("Agent bundles have no compatible metric keys in common")
  if dropped:
    shown = ", ".join(f"'{key[:_MAX_KEY_CHARS]}'" for key in dropped[:_MAX_REPORTED_KEYS])
    extra = f" (+{len(dropped) - _MAX_REPORTED_KEYS} more keys)" if len(dropped) > _MAX_REPORTED_KEYS else ""
    warnings.warn(f"Metric aggregation omitted incompatible or unshared keys: {shown}{extra}.",
                  RuntimeWarning, stacklevel=3)
  return scalars, histograms


def _reduce_metrics(metrics_list: list[MetricsBundle]) -> tuple[MetricsBundle, list[float]]:
  all_keys, hist_keys = _compatible_metric_keys(metrics_list)

  base_names: dict[str, str] = {}
  for key in all_keys:
    for suffix in _SUFFIXES:
      if key.endswith(suffix):
        base = key[: -len(suffix)]
        if base in base_names and base_names[base] != suffix:
          raise ValueError(
            f"Metric '{base}' has conflicting reductions: "
            f"'{base_names[base]}' and '{suffix}'"
          )
        base_names[base] = suffix
        break

  reduced_scalars: dict[str, float] = {}
  for base, suffix in base_names.items():
    key = base + suffix
    if suffix == "_sum":
      reduced_scalars[base] = sum(m.scalars[key] for m in metrics_list)
    elif suffix == "_avg":
      reduced_scalars[base] = _pooled_avg(key, metrics_list)
    elif suffix == "_min":
      reduced_scalars[base] = min(m.scalars[key] for m in metrics_list)
    elif suffix == "_max":
      reduced_scalars[base] = max(m.scalars[key] for m in metrics_list)

  summed_histograms: dict[str, list[float]] = {}
  for key in hist_keys:
    acc = list(metrics_list[0].histograms[key])
    for m in metrics_list[1:]:
      lst = m.histograms[key]
      if len(lst) != len(acc):
        raise ValueError(f"Histogram '{key}' has mismatched lengths across agents")
      for i in range(len(acc)):
        acc[i] += lst[i]
    summed_histograms[key] = acc

  carried_edges: dict[str, list[float]] = {}
  for key in hist_keys:
    edges = (metrics_list[0].histogram_edges or {}).get(key)
    if edges is not None:
      carried_edges[key] = list(edges)

  bundle = MetricsBundle(
    scalars=reduced_scalars, histograms=summed_histograms, histogram_edges=carried_edges,
  )

  weight_base = _weight_n_base(base_names)
  if weight_base:
    weights = [m.scalars[weight_base + "_sum"] for m in metrics_list]
  else:
    weights = [1.0] * len(metrics_list)

  return bundle, weights


def _check_weights(agents: int, weights: list[float]) -> None:
  """A round with no agent result at all has nothing to skip and nothing to average."""
  if agents == 0:
    raise ValueError(
      "weighted_fedavg got no agents to average: param_dicts is empty. A round with no agent "
      "state to merge is a bug in the aggregate() that called it, not an average of nothing."
    )
  if len(weights) > agents:
    warnings.warn(
      f"weighted_fedavg got {len(weights)} weights for {agents} agent results and dropped the "
      f"last {len(weights) - agents}: a weight with no agent behind it lands in the divisor and "
      f"scales the whole model down. Every weight belongs to one agent, in the same order, so "
      f"pass the weights aggregate_metrics returned alongside the same agent_states it read.",
      RuntimeWarning, stacklevel=3,
    )


def _numeric(weight: object) -> bool:
  try:
    math.isfinite(weight)  # type: ignore[arg-type]
    return True
  except (TypeError, ValueError, OverflowError):
    return False


def _schema(params: dict[str, torch.Tensor]) -> tuple:
  return tuple(sorted((key, tuple(value.shape), value.dtype) for key, value in params.items()))


def _describe(schema: tuple) -> str:
  return ", ".join(
    f"{key}{list(shape)}:{str(dtype).replace('torch.', '')}" for key, shape, dtype in schema
  )


def _weight_cap(round_weights: list) -> float:
  """No agent may outweigh the round it is in by orders of magnitude and so become the average."""
  if not round_weights:
    return math.inf
  # the lower median, so no single agent can raise the bar it is measured against
  anchor = statistics.median_low(round_weights)
  # an anchor of zero would cap out every positive weight, so the round's own largest stands in
  return _WEIGHT_OUTLIER_FACTOR * anchor if anchor > 0.0 else max(round_weights)


def _usable_results(
    param_dicts: list, weights: list,
) -> tuple[list[int], dict[int, str], tuple[str, ...]]:
  """One broken agent must not fail the round, so its whole result is skipped and the rest go on."""
  skipped: dict[int, str] = {}
  candidates: list[int] = []
  for i, params in enumerate(param_dicts):
    if params is None:
      skipped[i] = "sent no params"
    elif not params:
      # an empty dict is no parameter schema, so it neither averages nor competes for the majority
      skipped[i] = "sent an empty params dict (no trainable params)"
    elif i >= len(weights):
      # weights are positional, so a short list leaves the tail agents with no weight of their own
      skipped[i] = "has no weight"
    elif not _numeric(weights[i]):
      skipped[i] = f"has a weight that is not a number ({weights[i]!r})"
    elif not math.isfinite(weights[i]):
      # a nan or inf weight turns every averaged parameter into nan, model and next round with it
      skipped[i] = f"has a weight that is not finite ({weights[i]})"
    elif weights[i] < 0.0:
      # a negative weight subtracts the agent's parameters instead of averaging them in
      skipped[i] = f"has a negative weight ({weights[i]})"
    elif any(not bool(torch.isfinite(value).all()) for value in params.values()):
      skipped[i] = "sent values that are not finite"
    else:
      candidates.append(i)

  cap = _weight_cap([weights[i] for i in candidates if weights[i] > 0.0])
  groups: dict[tuple, list[int]] = {}
  positive = any(weights[i] > 0.0 for i in candidates)
  for i in candidates:
    if positive and weights[i] == 0.0:
      skipped[i] = "has zero weight"
    elif weights[i] > cap:
      skipped[i] = f"has a weight far over the round's median ({weights[i]} over {cap})"
    else:
      groups.setdefault(_schema(param_dicts[i]), []).append(i)

  ranked = sorted(groups.items(), key=lambda item: len(item[1]), reverse=True)
  if len(ranked) > 1 and len(ranked[0][1]) == len(ranked[1][1]):
    first, second = ranked[0][0], ranked[1][0]
    names = {key for key, _, _ in first} != {key for key, _, _ in second}
    what = "different parameter names" if names else "different parameter shapes or dtypes"
    raise ValueError(
      f"weighted_fedavg got {what} from the agents of this round, and no majority to believe "
      f"over the rest: {len(ranked[0][1])} agents sent '{_describe(first)}' and as many sent "
      f"'{_describe(second)}'. Check that every agent runs the same net."
    )
  for _, group in ranked[1:]:
    for i in group:
      skipped[i] = "off the majority parameter schema"

  schema, kept = ranked[0] if ranked else ((), [])
  return kept, skipped, tuple(key for key, _, _ in schema)


def _report_skips(who: str, total: int, kept: list, skipped: dict,
                  max_skipped_share: float = 1.0, stacklevel: int = 3) -> None:
  """What a round does about the agents it dropped: go on, or fail because too many are gone."""
  if not kept:
    raise ValueError(
      f"{who} has no agent result it can average: all {total} of this round were skipped, as "
      f"{skipped}. The round has nothing to average, so the model would be the one the agents "
      f"already trained from."
    )
  if len(skipped) > max_skipped_share * total:
    raise ValueError(
      f"{who} skipped {len(skipped)} of {total} agent results, over the max_skipped_share="
      f"{max_skipped_share} of a round this task allows: {skipped}. Too much of the round is unusable "
      f"to call what is left an average of it. Fix what the agents send, or raise max_skipped_share."
    )
  if skipped:
    warnings.warn(
      f"{who} skipped {len(skipped)} of {total} agent results and went on with the remaining "
      f"{len(kept)}: {skipped}.",
      RuntimeWarning, stacklevel=stacklevel,
    )


def weighted_fedavg(
    param_dicts: list[dict[str, torch.Tensor]],
    weights: list[float],
    max_skipped_share: float = 1.0,
) -> dict[str, torch.Tensor]:
  _check_weights(len(param_dicts), weights)
  kept, skipped, _ = _usable_results(param_dicts, weights)
  _report_skips("weighted_fedavg", len(param_dicts), kept, skipped, max_skipped_share, stacklevel=3)
  return _average_parameters([param_dicts[i] for i in kept], [weights[i] for i in kept])


def _average_parameters(param_dicts: list[dict[str, torch.Tensor]], weights: list[float]
                        ) -> dict[str, torch.Tensor]:
  total = sum(weights)
  if not math.isfinite(total):
    raise ValueError(
      f"weighted_fedavg got weights that overflow a float when summed over the {len(param_dicts)} "
      f"agent results it could average, so every share would be zero and every averaged "
      f"parameter with it. Most of this round reported an 'n' that counts no rows anything "
      f"could hold."
    )
  if total == 0.0:
    raise ValueError(
      f"weighted_fedavg got weights that sum to zero across the {len(param_dicts)} agent results it "
      f"could average, so every averaged parameter would be zero. Either none of them trained "
      f"on anything, or the 'n' they reported counts something else."
    )
  shares = [weight / total for weight in weights]
  # the keys every kept agent agreed on, so submission order decides neither them nor their order
  result = {}
  for key in sorted(param_dicts[0]):
    average = param_dicts[0][key] * shares[0]
    for params, share in zip(param_dicts[1:], shares[1:]):
      if average.dtype in (torch.float16, torch.bfloat16):
        average.add_(params[key] * share)
      else:
        average.add_(params[key], alpha=share)
    result[key] = average
  return result
