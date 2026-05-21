"""Backward-compat shim — builders are replaced by converters."""

from ifed_compiler.converters import _compile_converters


def _compile_builders(plan, record_classes: dict[str, type], builders: dict, output_dir: str) -> dict[str, str]:
  _compile_converters(plan, builders, record_classes, output_dir)
  return {}
