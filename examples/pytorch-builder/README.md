# Training and preprocessing

A plain network with `build_train`, row filtering, derived features, custom loss, holdout evaluation, and registered scalar/histogram metrics. SGD, Adam, and AdamW share one plan. The script saves `model.pt`.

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
uv run python iris.py --server local --optimizer adamw --device auto
uv run python iris.py --server local --device cpu
uv run python iris.py --server https://ifed.example.org --gpu
```

`--device auto|cpu|mps|cuda` selects local execution. Remote `--gpu` requires an accelerator; `--no-gpu` requires CPU; omitting both allows automatic selection. Explicit unavailable devices fail.


## Attach to a remote task

```bash
uv run python iris.py --server https://ifed.example.org --no-wait
# Copy the printed task ID, then resume waiting from another Python process:
uv run python iris.py --server https://ifed.example.org --attach-to TASK_ID
```

`--no-wait` leaves the task running after the script exits. The script builds its local plan
on every run and passes `attach_to` to `ifed.submit`. Attachment uses that plan to decode the
existing task's result; the remote task keeps its submitted plan.
The server must include the attachment endpoint. Local execution does not support attachment.
