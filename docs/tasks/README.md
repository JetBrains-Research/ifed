# Write a task

[IFED](../../README.md) / [Docs](../README.md) / Task writers

Start with a local example, then adapt it to your model or computation.

## Choose your framework

- **[PyTorch](pytorch/README.md)** — train an ordinary PyTorch network, evaluate a model, or collect statistics. Build and run your task from Python. [Start locally →](pytorch/quickstart.md)
- **[Kotlin](kotlin/README.md)** — compute over typed records using Kotlin functions. [Start in simulation →](quickstart.md#kotlin-quickstart)

## Run and inspect

| | PyTorch | Kotlin |
|---|---|---|
| Configure | Python builder and datastore arguments | [task.yaml](task-yaml.md) |
| Run locally | [Python quickstart](pytorch/quickstart.md) | [Simulation](quickstart.md#run-in-simulation) with [simulation.yaml](simulation-yaml.md) |
| Read results | [Task results](viewing-results.md#pytorch-save-results-in-your-script) | [Export and resume](viewing-results.md) |

## Find more

- [Examples](../examples/README.md) — training, evaluation, collection and interactive tasks.
- [Training metrics backends](metrics-backends.md) — send remote task metrics to Trackio or meter logs.
- [Troubleshooting](troubleshooting.md) — help when a task fails.
- [CLI reference](../cli/README.md) — commands and flags.
- [Concepts](../concepts.md) and [glossary](../glossary.md) — optional background.
