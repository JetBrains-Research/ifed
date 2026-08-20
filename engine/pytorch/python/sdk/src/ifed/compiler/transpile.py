"""Phase 3: produce the TorchScript-ready entry module."""

from ifed.compiler.entry import build
from ifed.compiler.symbols import AnalysisResult
from ifed_agent_abi import get_library


def transpile(model_class, *, analysis: AnalysisResult) -> object:
  get_library()
  return build(model_class, analysis)
