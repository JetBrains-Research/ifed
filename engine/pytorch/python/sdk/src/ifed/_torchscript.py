"""Thin wrappers over the three ``torch.jit`` calls the SDK makes.

IFED stays on TorchScript on purpose, so each call mutes torch's deprecation warning for its
own duration only: the SDK is imported into user notebooks and must not touch their global
warning filters. Matched by message, not by category: torch's other FutureWarnings — notably
the "not supported in Python 3.14+ and may break" notice — are the author's to see.
"""

import warnings

import torch

_DEPRECATION = r"`torch\.jit\.[a-z_]+` is deprecated"


def _mute():
  warnings.filterwarnings("ignore", category=FutureWarning, message=_DEPRECATION)


def script(*args, **kwargs):
  """``torch.jit.script``, without the deprecation warning."""
  with warnings.catch_warnings():
    _mute()
    return torch.jit.script(*args, **kwargs)


def save(*args, **kwargs):
  """``torch.jit.save``, without the deprecation warning. Takes a path or a file object."""
  with warnings.catch_warnings():
    _mute()
    return torch.jit.save(*args, **kwargs)


def load(*args, **kwargs):
  """``torch.jit.load``, without the deprecation warning."""
  with warnings.catch_warnings():
    _mute()
    return torch.jit.load(*args, **kwargs)
