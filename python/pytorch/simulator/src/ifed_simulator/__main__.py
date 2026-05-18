import argparse
import sys

from ifed_simulator import simulate


def main():
  parser = argparse.ArgumentParser(description="IFED local simulator")
  parser.add_argument("plan", help="path to plan.py")
  parser.add_argument("--iterations", type=int, default=1)
  parser.add_argument("--work-dir", default=None)
  args = parser.parse_args()
  simulate(args.plan, iterations=args.iterations, work_dir=args.work_dir)


if __name__ == "__main__":
  main()
