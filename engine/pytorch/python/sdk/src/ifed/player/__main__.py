import sys

print(
  "ifed.player is not a CLI tool — call play() from your plan.py's __main__ block.\n"
  "Example:\n"
  "  if __name__ == '__main__':\n"
  "      from ifed.player import play\n"
  "      play(__file__, datasets=[{'MyDataset': records}])",
  file=sys.stderr,
)
sys.exit(1)
