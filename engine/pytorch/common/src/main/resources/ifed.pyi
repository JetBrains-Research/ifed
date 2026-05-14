"""Type stubs for ifed.py — keep in sync with the implementation."""

from enum import IntFlag
from typing import Any, ClassVar, Dict, Optional, Type, Union

import torch
import torch.nn as nn


class EvalStage(IntFlag):
    BEFORE_TRAIN = 1
    AFTER_EPOCH = 2
    AFTER_TRAIN = 4


class StringColumn:
    offsets: Any
    data: Any
    def __init__(self, offsets: Any, data: Any) -> None: ...
    def lengths(self) -> Any: ...
    def __len__(self) -> int: ...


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


class FieldRef:
    name: str
    dtype: type
    value: Any
    def __init__(self, name: str, dtype: type, value: Any) -> None: ...


class StringFieldRef:
    name: str
    value: StringColumn
    def __init__(self, name: str, value: StringColumn) -> None: ...


class _TypeDescriptor:
    dtype: type
    def __init__(self, dtype: type) -> None: ...
    def __getitem__(self, size: int) -> Any: ...


Int: _TypeDescriptor
Float: _TypeDescriptor
Bool: _TypeDescriptor
String: _TypeDescriptor


class Dataset:
    """Subclasses get ``.Record`` auto-generated as a NamedTuple. Stub uses
    open kwargs/attr access since per-subclass field sets cannot be
    expressed without codegen."""

    class Record:
        def __init__(self, **kwargs: Any) -> None: ...
        def __getattr__(self, name: str) -> Any: ...

    @classmethod
    def _get_fields(cls) -> list[Field]: ...
    def fields(self) -> list[FieldRef]: ...
    def string_fields(self) -> list[StringFieldRef]: ...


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


class Flow:
    class Train:
        optimizer: Optional[_OptimizerBase]
        local_epochs: int
        shuffle: bool
        evaluate: Optional["Flow.Train.Evaluate"]

        class Evaluate:
            stage: EvalStage
            dataset_frac: float
            def __init__(self, stage: EvalStage, dataset_frac: float) -> None: ...

        def __init__(
            self,
            optimizer: Optional[_OptimizerBase] = ...,
            local_epochs: int = ...,
            shuffle: bool = ...,
            evaluate: Optional["Flow.Train.Evaluate"] = ...,
        ) -> None: ...
        def _to_json(self) -> dict: ...

    class Evaluate:
        def __init__(self) -> None: ...
        def _to_json(self) -> dict: ...


class FederateConfig:
    DEFAULT_PREPROCESS_CONTEXT_SIZE_LIMIT_BYTES: ClassVar[int]

    flow: Union[Flow.Train, Flow.Evaluate]
    batch_size: int
    preprocess_cache: bool
    preprocess_context_size_limit_bytes: int

    def __init__(
        self,
        flow: Union[Flow.Train, Flow.Evaluate],
        batch_size: int = ...,
        preprocess_cache: bool = ...,
        preprocess_context_size_limit_bytes: int = ...,
    ) -> None: ...


def load_params(model: nn.Module, params: Dict[str, torch.Tensor]) -> None: ...


def dump_params(model: nn.Module) -> Dict[str, torch.Tensor]: ...


def federate(
    model_class: type,
    agent_state: Any,
    **datasets: list,
) -> Any: ...
