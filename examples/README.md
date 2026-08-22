# IFED examples

[IFED](../README.md) / Examples

This directory contains self-contained federated task examples. Each example runs via `ifed task play <dir>` (single process, no infrastructure) or `ifed task run <dir> --server simulation` (full local stack). `--server` defaults to `prod`, so omitting it submits the example to production.

`pytorch-notebook` and `pytorch-script` are the exceptions: they call `ifed.submit(plan, datastore)` from Python — a Jupyter notebook and a plain script — so there is no plan directory for `ifed task` to play. A `FederatedDatastore` submits to a driver, a `LocalDatastore` runs the same plan in that process. Each ships a `run.sh` that starts a local stack for its own simulation mode.

For the full catalog with feature matrix and reading order, see [`docs/examples/README.md`](../docs/examples/README.md).
