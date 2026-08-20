import os

PLAN_DIR = os.path.dirname(os.path.abspath(__file__))
BUILD_DIR = os.path.join(PLAN_DIR, ".build")


if __name__ == "__main__":
  from ifed.player import play

  datasets = [{
    "SampleDataset": [
      {"ii": 5, "ff": 10.5, "ss": "hello", "bb": True},
      {"ii": 6, "ff": 11.5, "ss": "hello1", "bb": False},
      {"ii": 7, "ff": 12.5, "ss": "hello2", "bb": True},
    ]
  }, {
    "SampleDataset": [
      {"ii": 5, "ff": 10.5, "ss": "hello", "bb": True},
      {"ii": 6, "ff": 11.5, "ss": "hello1", "bb": False},
      {"ii": 7, "ff": 12.5, "ss": "hello2", "bb": True},
    ]
  }]

  play(PLAN_DIR, datasets=datasets, work_dir=BUILD_DIR)
