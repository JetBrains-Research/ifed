# DP federated regression with opaque.federated

The central [opaque](https://github.com/JetBrains-Research/opaque) DP-SGD loop
with its data primitives swapped for their federated twins — the same Iris
regression as [functional-regression](../functional-regression/README.md),
now with per-**client** clipping executed on IFED:

| central | here |
|---|---|
| `Dataset` | `ifed.Population("/hive", datasets=[Iris])` |
| `BMinSepSampler` | `fed.MinSepSampler(population, batch_size, bands)` |
| `DataLoader(dataset, batch_sampler=...)` | `fed.DataLoader(population, batch_sampler=..., rounds=N)` |
| `clipped_grad(loss, clipping_norm=C)` | `fed.clipped_grad(loss, client, clipping_norm=C, params=..., data=Iris)` |
| `gaussian_noise`, `sgd`, `torchopt.apply_updates` | unchanged |

One `clipped_grad` = ONE interactive IFED task; each loop iteration runs one
federated round of it. With `--bands b > 1`, agent-side assign-separation
guarantees a client that served round `r` sits out until round `r + b` for the
whole run — the participation structure BandMF (non-amplified) accounting
needs (`opaque.dpftrl.accounting`: `min_sep = bands`,
`max_participations = ceil(rounds / bands)`).

## Prerequisites

- A **sibling opaque checkout**: clone `JetBrains-Research/opaque` next to
  this repo (the example's `pyproject.toml` references
  `../../../opaque/packages/*`, editable).
- **ifed Python packages come from the pinned integration branch on git**, not
  from the local tree — opaque-federated's workspace pins them by URL and uv
  rejects mixed URL/path sources for one package. Push local ifed changes to
  the branch for this example to see them.
- The IFED tool JAR (`./gradlew :tool:shadowJar`) and the native agent bridge
  (`make -C engine/pytorch/python build-native`) for the local simulation. If
  the ifed-native wheel was installed bridge-less (`IFED_BRIDGE_OPTIONAL=1`),
  point `IFED_BRIDGE_PATH` at `engine/pytorch/agent/build/native-libs`.
- `uv`, and a Rust toolchain (opaque-accounting builds a native extension).

## Run

Local simulation (the client boots a real IFED stack from `datasets.yaml`):

```bash
uv sync
uv run python main.py --rounds 30
```

Against a live deployment (agents already hold Iris data):

```bash
uv run python main.py --endpoint http://localhost:15004 --population /hive
```

Useful knobs: `--cohort` (exact clients per round), `--bands` (min-separation),
`--clip` (per-client L2 norm C), `--sigma` (noise multiplier), `--lr`.

## What to look at

- `main.py` — the loop body is byte-for-byte central opaque DP-SGD; only the
  data primitives changed.
- `opaque.federated.clipped_grad` (opaque repo) — eager compile, lazy
  interactive-run open, `ClippedPytree` reconstruction (`max_norm = C / k`).
- [docs/dev/opaque-federated.md](../../docs/dev/opaque-federated.md) — the
  design: session scope, exact-cardinality cohorts, sampling honesty, failure
  semantics.
