# Summarize two datasets

`summarize(iris: Iris, counts: Counts)` binds two independent datasets already available in `/hive`. Each agent returns the number of flowers, total sepal length, and sum of `Counts.count`. `combine()` adds the contributions; the script computes the global mean sepal length from the combined totals.

The datasets can have different lengths: no row matching is needed. Local and simulation runs give each of two agents 150 Iris rows and three Counts rows.

## Run

From this directory:

```bash
uv sync
./setup.sh
uv run python summary.py local
```

Expected local output:

```text
Flowers: 300
Mean sepal length: 5.8433
Count total: 30
```

For a local server and two agents:

```bash
./run.sh simulation
```

For the existing `/hive` agents:

```bash
./run.sh prod
```

Remote totals depend on the contributing agents. `IFED_POPULATION` defaults to `/hive`; set it to select another population whose agents provide `Iris` and `Counts`.

For remote task attachment, see the [builder example](../pytorch-builder/README.md#attach-to-a-remote-task) and [session example](../pytorch-text-session/README.md#attach-and-continue).
