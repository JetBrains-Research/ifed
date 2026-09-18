# PyTorch federated task

`plan.py` builds an Iris classifier with `ifed.build_train()` and runs it with
`ifed.submit()`. The network is an ordinary PyTorch `nn.Sequential`.

```bash
uv run python plan.py                         # local check with synthetic data
uv run python plan.py --server stgn          # staging agents
uv run python plan.py --server prod          # production agents
uv run python plan.py --server stgn --iterations 5
```

`make play`, `make stgn` and `make prod` provide the same shortcuts. Run `uv sync`
to prepare the environment for your editor; `uv run` also prepares it automatically.

The local check uses `LocalDatastore` in the Python process. Remote execution uses
`FederatedDatastore`; command-line options configure its population, agent count and requirements.
You can also pass a server URL. `ifed task run` is for Kotlin tasks.

Run `uv run python plan.py --help` to list all options. Settings previously in
`task.yaml` are available directly:

| Previous setting | Script argument |
|---|---|
| `population`, `cardinality`, `version` | `--population`, `--cardinality`, `--version` |
| `iterations` | `--iterations` |
| `assignSeparation.iterationDelta` | `--assign-separation` |
| `datasets` | Repeat `--dataset '<JSON object>'` |
| `cpuCount`, `memoryMb`, `diskAvailableMb` | `--cpu-count`, `--memory-mb`, `--disk-available-mb` |
| `gpu`, `gpuMemoryMb`, `gpuName` | `--gpu true\|false`, `--gpu-memory-mb`, `--gpu-name` |
| `sandboxHeapMb` | `--sandbox-heap-mb` |
| `os`, `arch` | `--os`, `--arch` |
| `engineVersion`, `runtimeVersion` | `--engine-version`, `--runtime-version` |
| `metrics.backend`, `metrics.project` | `--metrics`, `--metrics-project` |

List options (`--os`, `--arch`, `--gpu-name`, `--engine-version`) take comma-separated
values. Quote version wildcards. Dataset objects use SDK field names: `name`,
`min_count` (formerly `minCount`), `slice`, `version`, and optional `alias`.
Omit `--dataset` to infer policies from the plan.

```bash
uv run python plan.py --server stgn --population /hive --cardinality 4 \
  --iterations 5 --assign-separation 1 --gpu false --memory-mb 4096 \
  --dataset '{"name":"Iris","min_count":10,"slice":100,"version":"1.*"}' \
  --metrics trackio --metrics-project iris-demo
```

Remote settings require a remote `--server`; the local smoke test accepts
`--iterations` and `--cardinality`. Metrics reporting is off unless `--metrics`
is supplied. The default agent runtime range is `*`; the agent ABI version is
pinned automatically unless `--engine-version` is supplied.

The script waits for completion, prints metrics and saves weights to `model.pt`.
Leaving the `with ifed.submit(...)` block cleans scratch files and cancels an
unfinished remote task.

- `plan.py`: dataset, plan builder and execution settings.
- `pyproject.toml`: Python dependencies.
- `Makefile`: local and remote execution shortcuts.
- `type`: engine marker for CLI tools such as `ifed task play`.

Task settings live in Python; this scaffold does not use `task.yaml` or
`simulation.yaml`. The local check runs in-process and does not start service infrastructure.

See https://github.com/JetBrains-Research/ifed/tree/main/docs/tasks/pytorch.
