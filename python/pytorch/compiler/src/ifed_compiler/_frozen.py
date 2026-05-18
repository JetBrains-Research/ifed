"""Frozen parameter detection for the plan compiler."""

import torch.nn as nn


def _dedup(items: list[str]) -> list[str]:
  seen: set[str] = set()
  out: list[str] = []
  for x in items:
    if x not in seen:
      seen.add(x)
      out.append(x)
  return out


def _coalesce_prefixes(
  frozen_names: list[str], all_names: list[str]
) -> tuple[list[str], list[str]]:
  """Group frozen param names into the smallest set of submodule prefixes.

  Returns ``(prefixes, exacts)``: ``prefixes`` covers fully-frozen submodules
  (``"ref_model."``); ``exacts`` are full param paths that could not be
  coalesced. Exact match on the C++ side prevents top-level ``w`` from
  shadowing trainable ``weight``. Empty/blank names raise ``ValueError`` so
  a malicious plan cannot smuggle a universal match.
  """
  for n in frozen_names:
    if not isinstance(n, str) or n == "" or n.strip() == "":
      raise ValueError(
        f"Frozen parameter name must be a non-empty, non-blank string; got {n!r}."
      )
  for n in all_names:
    if not isinstance(n, str) or n == "" or n.strip() == "":
      raise ValueError(
        f"Model parameter name must be a non-empty, non-blank string; got {n!r}."
      )

  if not frozen_names:
    return [], []

  frozen_set = set(frozen_names)

  top_to_all: dict[str, list[str]] = {}
  for name in all_names:
    if "." in name:
      top = name.split(".", 1)[0]
      top_to_all.setdefault(top, []).append(name)

  coalesced_tops: set[str] = set()
  for top, names in top_to_all.items():
    if all(n in frozen_set for n in names):
      coalesced_tops.add(top)

  prefixes: list[str] = []
  for top in sorted(coalesced_tops):
    if top == "" or top.strip() == "":
      raise ValueError(
        "Refusing to emit an empty prefix — this would match every parameter."
      )
    prefixes.append(f"{top}.")

  exacts: list[str] = []
  for name in frozen_names:
    if "." in name:
      top = name.split(".", 1)[0]
      if top in coalesced_tops:
        continue
      exacts.append(name)
    else:
      exacts.append(name)

  prefixes = _dedup(prefixes)
  exacts = _dedup(exacts)
  return prefixes, exacts


def _detect_frozen_param_prefixes(
  model: nn.Module,
) -> tuple[list[str], list[str]]:
  """Return ``(prefixes, exacts)`` for frozen parameters; see ``_coalesce_prefixes``."""
  all_names: list[str] = []
  frozen_names: list[str] = []
  for name, param in model.named_parameters():
    all_names.append(name)
    if not param.requires_grad:
      frozen_names.append(name)
  return _coalesce_prefixes(frozen_names, all_names)


def _is_frozen(param_name: str, prefixes: list[str], exacts: list[str]) -> bool:
  """Compile-time mirror of starts_with_any / name_equals_any used by the AST
  rewriter to elide frozen params from load/dump bodies."""
  for prefix in prefixes:
    if not prefix:
      continue
    if param_name.startswith(prefix):
      return True
  for exact in exacts:
    if not exact:
      continue
    if param_name == exact:
      return True
  return False
