# Collect and map-reduce

`build_collect` runs a stateful `StatsMapper` on each agent. A typed `Stats` contribution contains counts, sums, minima, and maxima. The reducer returns `Scale`; the client writes `scale.json`. No training model is needed.

## Run

From this directory:

```bash
uv sync
./setup.sh
uv run python iris.py local
```

For a local server and two agents:

```bash
./run.sh simulation
```

For an existing federation, pass `stgn`, `prod`, or a server URL in place of `local`. Its agents must provide the declared datasets. `IFED_POPULATION` defaults to `/hive`.
