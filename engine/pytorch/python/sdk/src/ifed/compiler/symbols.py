"""Data structures for the interface between compiler phases."""

from dataclasses import dataclass


@dataclass
class AnalysisResult:
  config_json: dict
  evaluate_present: bool
