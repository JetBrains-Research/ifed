# Evaluation and metrics

Train an Iris model, load its weights, then measure it with `build_evaluate` and `MulticlassMetrics`. The evaluation result contains metrics and no parameters. `binary.py` also demonstrates staged binary metrics, pooled ROC histograms, derived AUC, and `push_metrics`. It writes `roc.json`.

## Run

From this directory:

```bash
uv sync
./setup.sh
uv run python iris.py --server local
```

For a local simulation:

```bash
./run.sh simulation
```

For an existing federation, pass a server URL in place of `local`. Its agents must provide the declared datasets. `IFED_POPULATION` defaults to `/hive`.

Additional options:

```bash
uv run python iris.py --server https://ifed.example.org --metrics trackio
```

For remote task attachment, see the [builder example](../pytorch-builder/README.md#attach-to-a-remote-task) and [session example](../pytorch-text-session/README.md#attach-and-continue).
