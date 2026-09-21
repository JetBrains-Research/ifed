# Training and preprocessing

A plain network with `build_train`, row filtering, derived features, custom loss, holdout evaluation, and registered scalar/histogram metrics. SGD, Adam, and AdamW share one plan. The script saves `model.pt`.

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

Additional options:

```bash
uv run python iris.py local --optimizer adamw --device auto
uv run python iris.py local --device cpu
uv run python iris.py stgn --gpu
```

`--device auto|cpu|mps|cuda` selects local execution. Remote `--gpu` requires an accelerator; `--no-gpu` requires CPU; omitting both allows automatic selection. Explicit unavailable devices fail.
