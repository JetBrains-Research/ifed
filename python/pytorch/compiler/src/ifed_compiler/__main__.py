import os
import sys


def main():
  if len(sys.argv) < 4:
    print(
      f"Usage: {sys.argv[0]} <plan.py> <model_output.pt> <model_class_output.txt> "
      f"[--export-weights <path>] [--extract-config <path>]",
      file=sys.stderr,
    )
    sys.exit(1)

  for i in range(1, len(sys.argv)):
    if sys.argv[i].startswith("-"):
      continue
    if i > 1 and sys.argv[i - 1].startswith("-"):
      sys.argv[i] = os.path.abspath(sys.argv[i])
      continue
    sys.argv[i] = os.path.abspath(sys.argv[i])

  plan_path = sys.argv[1]
  model_output = sys.argv[2]
  model_class_output = sys.argv[3]

  export_weights = None
  extract_config = None
  if "--export-weights" in sys.argv:
    idx = sys.argv.index("--export-weights")
    export_weights = sys.argv[idx + 1]
  if "--extract-config" in sys.argv:
    idx = sys.argv.index("--extract-config")
    extract_config = sys.argv[idx + 1]

  from ifed_compiler import compile_plan
  compile_plan(plan_path, model_output, model_class_output,
               extract_config=extract_config, export_weights=export_weights)


if __name__ == "__main__":
  main()
