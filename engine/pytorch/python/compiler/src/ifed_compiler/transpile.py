"""Phase 3: Transpile the plan into a TorchScript-ready wrapper module."""

from ifed_compiler.rewriter import _generate_wrapper_from_analysis
from ifed_compiler.symbols import AnalysisResult
from ifed_native import get_library

def transpile(plan_dir, model_class, *, analysis: AnalysisResult, compile_dir: str) -> object:
  get_library()
  return _generate_wrapper_from_analysis(
    model_class, analysis, plan_dir=plan_dir, compile_dir=compile_dir,
  )
