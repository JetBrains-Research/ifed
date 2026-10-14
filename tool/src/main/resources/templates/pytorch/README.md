# Train an Iris classifier

`plan.py` builds an ordinary PyTorch network with `ifed.build_train()` and runs it with `ifed.submit()`.

## Run locally

```bash
uv run python plan.py
```

This runs three iterations with one local agent using synthetic data, prints training metrics, and saves weights to `model.pt`. It requires no account or server. `make play` runs the same command.

Open `plan.py` to change the network, loss, optimizer or data. Each invocation starts a new task and replaces `model.pt`.

## Run remotely

Sign in, then select a server and population:

```bash
ifed login --server https://ifed.example.org
uv run python plan.py --server https://ifed.example.org --population /hive --cardinality 2 --iterations 5
```

This requires two available agents in that population with compatible Iris data. Use the population supplied by your deployment. Set `IFED_SERVER` to your deployment URL to avoid repeating `--server`.

## Find task options

```bash
uv run python plan.py --help
```

The script supports iteration and agent counts, population/version filters, dataset policies, hardware requirements, engine/runtime versions and metrics reporting. Remote requirements need a remote `--server`. Settings live in Python.

`pyproject.toml` holds Python dependencies. Run `uv sync` to prepare the environment for your editor; `uv run` also prepares it automatically.

## Continue

- [Quickstart](https://github.com/JetBrains-Research/ifed/blob/main/docs/tasks/pytorch/quickstart.md) — understand the plan and load its saved weights.
- [Guides](https://github.com/JetBrains-Research/ifed/blob/main/docs/tasks/pytorch/README.md) — your own data, evaluation, collection and sessions.
- [Execution](https://github.com/JetBrains-Research/ifed/blob/main/docs/tasks/pytorch/running.md) — progress, cancellation and attachment.
