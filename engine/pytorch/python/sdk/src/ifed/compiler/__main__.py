import json
import os
import sys


def _cmd_compile():
  args = sys.argv[1:]
  seed_dir = None
  if "--seed-dir" in args:
    i = args.index("--seed-dir")
    seed_dir = os.path.abspath(args[i + 1])
    del args[i:i + 2]

  if len(args) < 2:
    print(
      f"Usage: {sys.argv[0]} <plan_dir_or_file> <output_dir> [--seed-dir <dir>]",
      file=sys.stderr,
    )
    sys.exit(1)

  plan_path = os.path.abspath(args[0])
  output_dir = os.path.abspath(args[1])

  from ifed.compiler import compile_plan
  compile_plan(plan_path, output_dir=output_dir, seed_dir=seed_dir)


def _cmd_analyze():
  if len(sys.argv) < 3:
    print(f"Usage: {sys.argv[0]} analyze <plan_dir_or_file>", file=sys.stderr)
    sys.exit(1)

  plan_path = os.path.abspath(sys.argv[2])

  from ifed.compiler.analyze import analyze
  from ifed.compiler.plan import _load_plan, detect
  import dataclasses
  loaded, plan_dir = _load_plan(plan_path)
  result = analyze(loaded, plan_dir, detect(loaded))
  print(json.dumps(dataclasses.asdict(result), indent=2, default=_json_default))


def _json_default(obj):
  if isinstance(obj, set):
    return sorted(obj)
  raise TypeError(f"Object of type {type(obj).__name__} is not JSON serializable")


def main():
  if len(sys.argv) >= 2 and sys.argv[1] == "analyze":
    _cmd_analyze()
  else:
    _cmd_compile()


if __name__ == "__main__":
  main()
