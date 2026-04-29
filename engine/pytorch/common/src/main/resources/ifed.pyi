"""Type stubs for the ifed module.

Hand-authored to give static analyzers (PyCharm, mypy, pyright) accurate
type info for the metaclass-generated Dataset.Record and the public surface
that is otherwise hidden behind dynamic Python.

Implementation lives in ifed.py — keep both files in sync.
"""

from typing import Any, ClassVar, Optional, Type

import torch


# ---------------------------------------------------------------------------
# Field / State descriptors
# ---------------------------------------------------------------------------

class Field:
    name: str
    field_type: type
    owner: type
    size: Optional[int]
    dtype: type

    def __init__(self, dtype: type = ..., size: Optional[int] = ...) -> None: ...
    def __set_name__(self, owner: type, name: str) -> None: ...
    def __get__(self, obj: Any, objtype: Optional[type] = ...) -> Any: ...
    def __set__(self, obj: Any, value: Any) -> None: ...
    @property
    def width(self) -> int: ...


class State:
    name: str
    owner: type
    dtype: type

    def __init__(self, dtype: type = ...) -> None: ...
    def __set_name__(self, owner: type, name: str) -> None: ...
    def __get__(self, obj: Any, objtype: Optional[type] = ...) -> Any: ...
    def __set__(self, obj: Any, value: Any) -> None: ...


def field(dtype: type = ..., size: Optional[int] = ...) -> Any: ...
def state(dtype: type = ...) -> Any: ...


# ---------------------------------------------------------------------------
# Dataset base class
# ---------------------------------------------------------------------------

class Dataset:
    """Base class for dataset definitions.

    Subclasses declare fields via :func:`field` / :func:`state`. The metaclass
    auto-generates ``<Subclass>.Record`` as a NamedTuple whose attributes
    match the declared fields.

    The stub models ``Record`` as a nested class with an open kwargs
    constructor and open attribute access — this is technically loose, but
    it lets static analyzers accept ``Iris.Record(field_a=..., field_b=...)``
    and ``record.field_a`` without false positives. The runtime metaclass
    generates a NamedTuple with the actual field names; the stub cannot
    express that (per-subclass field sets) without code generation.
    """

    class Record:
        def __init__(self, **kwargs: Any) -> None: ...
        def __getattr__(self, name: str) -> Any: ...

    @classmethod
    def _get_fields(cls) -> list[Field]: ...
    @classmethod
    def _get_states(cls) -> list[State]: ...


# ---------------------------------------------------------------------------
# Optimizer namespace
# ---------------------------------------------------------------------------

class _OptimizerBase:
    _type: str
    def _to_json(self) -> dict: ...


class _Sgd(_OptimizerBase):
    lr: float
    momentum: float
    weight_decay: float
    def __init__(self, lr: float = ..., momentum: float = ..., weight_decay: float = ...) -> None: ...


class _Adam(_OptimizerBase):
    lr: float
    beta1: float
    beta2: float
    weight_decay: float
    def __init__(
        self,
        lr: float = ...,
        beta1: float = ...,
        beta2: float = ...,
        weight_decay: float = ...,
    ) -> None: ...


class _AdamW(_OptimizerBase):
    lr: float
    beta1: float
    beta2: float
    weight_decay: float
    def __init__(
        self,
        lr: float = ...,
        beta1: float = ...,
        beta2: float = ...,
        weight_decay: float = ...,
    ) -> None: ...


class Optimizer:
    Sgd: ClassVar[Type[_Sgd]]
    Adam: ClassVar[Type[_Adam]]
    AdamW: ClassVar[Type[_AdamW]]


# ---------------------------------------------------------------------------
# FederateConfig
# ---------------------------------------------------------------------------

class FederateConfig:
    DEFAULT_PREPROCESS_CONTEXT_SIZE_LIMIT_BYTES: ClassVar[int]

    optimizer: _OptimizerBase
    local_epochs: int
    batch_size: int
    preprocess_cache: bool
    preprocess_context_size_limit_bytes: int

    def __init__(
        self,
        optimizer: _OptimizerBase,
        local_epochs: int = ...,
        batch_size: int = ...,
        preprocess_cache: bool = ...,
        preprocess_context_size_limit_bytes: int = ...,
    ) -> None: ...


# ---------------------------------------------------------------------------
# federate() — local eager-mode training entry point
# ---------------------------------------------------------------------------

def federate(
    model_class: type,
    agent_state: dict[str, torch.Tensor],
    **datasets: list,
) -> dict[str, torch.Tensor]:
    """Run one round of local training in eager mode.

    Args:
      model_class: a ``torch.nn.Module`` subclass with ``federate()``, ``forward()``,
        ``loss()`` (and optionally ``preprocess()``) methods.
      agent_state: mapping of parameter name to tensor (model weights from server).
      **datasets: keyword arguments mapping dataset names (matching Dataset
        subclass names referenced in forward/loss/preprocess) to lists of records.

    Returns:
      Updated agent state as ``dict[str, torch.Tensor]``.
    """
    ...
