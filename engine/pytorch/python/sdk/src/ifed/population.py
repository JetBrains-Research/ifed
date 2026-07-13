"""Federated vocabulary — ``Population`` and ``Cohort``.

``Population`` names *who* can serve a federated computation: a population URI
(the pool agents subscribe to, e.g. ``"/hive"``) plus the dataset ids those
agents must hold. It is the federated analogue of a ``torch.utils.data.Dataset``
— a sized-by-nobody, non-indexable collection of clients — and is deliberately
schema-free: a dataset id is just ``"Name"`` or ``"Name@version"``; the field
structure travels with the compiled plan (derived from the loss signature), not
with the population.

``Cohort`` is the federated analogue of a *batch*. Unlike a central batch it is
necessarily symbolic — the per-client contributions depend on the parameters,
so the "batch" cannot exist before the round executes. A ``Cohort`` therefore
carries only per-round configuration (round index, exact cohort size, the
minimum-separation policy) which the consumer resolves by running one federated
iteration. Loaders stamp ``rounds``/``population``/``origin`` onto the cohorts
they yield so a gradient function can lazily open the backing run and verify
every cohort came from the same loader.

Both classes are plain frozen dataclasses with no torch or HTTP dependencies.
"""

from dataclasses import dataclass, field
from typing import Any, Optional, Tuple


def _dataset_id(entry: Any) -> str:
  """Normalize a dataset reference to its id string.

  Accepts a dataset id string (``"Iris"`` or ``"Iris@1.2.3"``) or a class
  (e.g. an ``ifed.Dataset`` subclass), whose name becomes the id.
  """
  if isinstance(entry, type):
    entry = entry.__name__
  if not isinstance(entry, str):
    raise TypeError(f"dataset must be a string id or a class, got {type(entry).__name__}")
  if not entry or any(c.isspace() for c in entry):
    raise ValueError(f"invalid dataset id: {entry!r}")
  return entry


@dataclass(frozen=True)
class Population:
  """A named pool of agents holding the given datasets.

  Args:
    uri: Population URI agents subscribe to (must start with ``/``).
    datasets: Dataset ids the agents must hold — strings (``"Name"`` or
      ``"Name@version"``) or classes whose name is the id. Normalized to a
      tuple of strings.
  """

  uri: str = "/hive"
  datasets: Tuple[str, ...] = ()

  def __post_init__(self) -> None:
    if not self.uri.startswith("/"):
      raise ValueError(f"population uri must start with '/', got {self.uri!r}")
    normalized = tuple(_dataset_id(d) for d in self.datasets)
    object.__setattr__(self, "datasets", normalized)


@dataclass(frozen=True)
class Cohort:
  """A symbolic per-round batch spec: which round, how many clients, and under
  what participation constraints.

  ``size`` is an exact cardinality — the round collects contributions from
  exactly ``size`` clients. ``separation`` is the assign-separation policy
  (``assignSeparation.iterationDelta``): an agent that served round ``r`` is
  ineligible until round ``r + separation + 1``.

  ``rounds``, ``population`` and ``origin`` are stamped by the loader yielding
  the cohort; hand-constructed cohorts leave them ``None``.
  """

  round: int
  size: int
  separation: int = 0
  rounds: Optional[int] = None
  population: Optional[Population] = None
  origin: Optional[object] = field(default=None, compare=False)

  def __post_init__(self) -> None:
    if self.round < 0:
      raise ValueError(f"round must be >= 0, got {self.round}")
    if self.size < 1:
      raise ValueError(f"size must be >= 1, got {self.size}")
    if self.separation < 0:
      raise ValueError(f"separation must be >= 0, got {self.separation}")
    if self.rounds is not None and self.rounds < 1:
      raise ValueError(f"rounds must be >= 1, got {self.rounds}")
