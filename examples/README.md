# IFED examples

PyTorch examples run directly as Python scripts using `ifed.build_train`, `ifed.build_collect`, `ifed.build_evaluate`, `ifed.submit`, and `ifed.session`. They default to local execution.

```bash
cd examples/pytorch-builder
uv sync
./setup.sh
uv run python iris.py local
./run.sh simulation
```

Kotlin examples use `ifed task play <dir>` or `ifed task run <dir> --server simulation`.

See the [catalog](../docs/examples/README.md) for the nine PyTorch examples and their feature coverage.

Run `./examples/test.sh test simulation docker` from the repository root. The harness shares environment and local-stack setup through `run-python.sh`; Docker is skipped if an earlier mode fails.
