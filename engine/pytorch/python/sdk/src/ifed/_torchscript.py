"""TorchScript deprecation filtering and SDK wrappers."""

import warnings

import torch

_DEPRECATION = r"`torch\.jit\.[a-z_]+` is deprecated"


def suppress_deprecations():
  warnings.filterwarnings("ignore", category=FutureWarning, message=_DEPRECATION)


def script(*args, **kwargs):
  """``torch.jit.script``, without the deprecation warning."""
  with warnings.catch_warnings():
    suppress_deprecations()
    return torch.jit.script(*args, **kwargs)


def save(*args, **kwargs):
  """``torch.jit.save``, without the deprecation warning. Takes a path or a file object."""
  with warnings.catch_warnings():
    suppress_deprecations()
    return torch.jit.save(*args, **kwargs)


def load(*args, **kwargs):
  """``torch.jit.load``, without the deprecation warning."""
  with warnings.catch_warnings():
    suppress_deprecations()
    return torch.jit.load(*args, **kwargs)
