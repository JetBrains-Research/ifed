# Examples

[IFED](../../README.md) / [Docs](../README.md) / Examples

## PyTorch

PyTorch examples are executable Python scripts or notebooks. For a first run, use the [short quickstart](../tasks/pytorch/quickstart.md). These projects combine related features; choose the one that matches what you need next.

| Example | Focus |
|---|---|
| [pytorch-builder](../../examples/pytorch-builder/README.md) | Training and preprocessing |
| [pytorch-collect](../../examples/pytorch-collect/README.md) | Collect and map-reduce |
| [pytorch-evaluate](../../examples/pytorch-evaluate/README.md) | Evaluation and metrics |
| [pytorch-client-optimizer](../../examples/pytorch-client-optimizer/README.md) | Sessions and client-side optimization |
| [pytorch-text-session](../../examples/pytorch-text-session/README.md) | Text tokenization and traced models |
| [pytorch-multi-dataset](../../examples/pytorch-multi-dataset/README.md) | Summarize Iris and Counts together |
| [pytorch-custom-state](../../examples/pytorch-custom-state/README.md) | Custom state and frozen references |
| [pytorch-notebook](../../examples/pytorch-notebook/README.md) | Notebook-defined training |
| [pytorch-workspace](../../examples/pytorch-workspace/README.md) | Shared Python package |

```bash
cd examples/pytorch-builder
./setup.sh
IFED_LOCAL_SDK=true ./run.sh test
./run.sh simulation
```

Build the [local SDK artifacts](../dev/pytorch-local-sdk.md) first for an unpublished checkout. The `test` launcher runs in one Python process. `simulation` starts a local server and two agents. A server alias or URL submits through `ifed.submit` or `ifed.session`. Scripts default to local execution. PyTorch tasks are not launched with `ifed task run`.

Examples group related features so you can see them working together. Workspace tasks demonstrate ordinary imports and shared packages. Dataset-format coverage lives in [integration tests](../dev/testing.md).

## Kotlin

| Example | Focus |
|---|---|
| [counter](../../examples/kotlin-counter/README.md) | Distributed counting |
| [weighted-average](../../examples/kotlin-weighted-average/README.md) | Weighted custom aggregation |
| [transformer](../../examples/kotlin-transformer/README.md) | Virtual dataset filtering and state |
| [generator](../../examples/kotlin-generator/README.md) | Generator dataset |
| [multi-dataset](../../examples/kotlin-multi-dataset/README.md) | Multiple input datasets |
| [inline-values](../../examples/kotlin-inline-values/README.md) | Inline data |
| [slice](../../examples/kotlin-slice/README.md) | Dataset slicing |
| [multi-file](../../examples/kotlin-multi-file/README.md) | Multi-file Kotlin task |

```bash
ifed task play examples/kotlin-counter
ifed task run examples/kotlin-counter --server simulation
```

## Verification

```bash
./examples/test.sh test simulation docker
```

The matrix runs every retained example, including all recipes within combined examples. Docker is skipped if an earlier mode failed. The smoke set is `kotlin-counter` and `pytorch-text-session`; staging and production default to that set. `--filter` selects another subset.
