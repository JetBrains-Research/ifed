# Summarize two datasets

`summarize(iris: Iris, counts: Counts)` binds two independent datasets already available in `/hive`. Each agent returns the number of flowers, total sepal length, and sum of `Counts.count`. `combine()` adds the contributions; the script computes the global mean sepal length from the combined totals.

The datasets can have different lengths: no row matching is needed. By default, local and simulation tasks select one agent with 150 Iris rows and three Counts rows. Pass `--cardinality 2` to collect from two agents.

## Run

From this directory:

```bash
uv sync
./setup.sh
uv run python summary.py --server local
```

Expected local output:

```text
Flowers: 150
Mean sepal length: 5.8433
Count total: 15
```

For a local simulation:

```bash
./run.sh simulation
```

For the existing `/hive` agents:

```bash
./run.sh remote https://ifed.example.org
```

Remote totals depend on the contributing agents. `IFED_POPULATION` defaults to `/hive`; set it to select another population whose agents provide `Iris` and `Counts`.

For remote task attachment, see the [builder example](../pytorch-builder/README.md#attach-to-a-remote-task) and [session example](../pytorch-text-session/README.md#attach-and-continue).
