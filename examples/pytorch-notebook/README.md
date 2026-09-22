# Notebook-defined training

The notebook defines its dataset and network in cells, builds a plan with `build_train`, submits it, and loads the trained weights. Set `IFED_SERVER` to target a federation; it defaults to local execution. The harness executes the notebook and fails on cell errors.

## Run

From this directory:

```bash
uv sync
./setup.sh
uv run jupyter lab iris.ipynb
```

For a local server and two agents:

```bash
./run.sh simulation
```

For an existing federation, pass `stgn`, `prod`, or a server URL in place of `local`. Its agents must provide the declared datasets. `IFED_POPULATION` defaults to `/hive`.

For remote task attachment, see the [builder example](../pytorch-builder/README.md#attach-to-a-remote-task) and [session example](../pytorch-text-session/README.md#attach-and-continue).
