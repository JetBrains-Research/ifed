import argparse
import sys

from ifed_player import play


def main():
  parser = argparse.ArgumentParser(description="IFED local player")
  parser.add_argument("plan", help="path to plan.py")
  parser.add_argument("--iterations", type=int, default=1)
  parser.add_argument("--work-dir", default=None)
  args = parser.parse_args()
  play(args.plan, iterations=args.iterations, work_dir=args.work_dir)


if __name__ == "__main__":
  main()
