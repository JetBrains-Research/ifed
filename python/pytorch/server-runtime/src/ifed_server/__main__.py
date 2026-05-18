import sys


def main():
  if len(sys.argv) < 4:
    print(
      f"Usage: {sys.argv[0]} <phase> <server_py_path> <context_json>",
      file=sys.stderr,
    )
    sys.exit(1)

  phase = sys.argv[1]
  server_py_path = sys.argv[2]
  context_json = sys.argv[3]

  from ifed_server._phases import run_phase
  run_phase(phase, server_py_path, context_json)


if __name__ == "__main__":
  main()
