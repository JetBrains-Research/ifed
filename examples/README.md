# IFED examples

[IFED](../README.md) / Examples

This directory contains self-contained federated task examples. Each example runs via `ifed task play <dir>` (single process, no infrastructure) or `ifed task run <dir> --server simulation` (full local stack). `--server` defaults to `prod`, so omitting it submits the example to production.

`pytorch-notebook` is the exception: it submits to a remote driver from a Jupyter notebook via `ifed.submit()` and cannot be played or simulated.

For the full catalog with feature matrix and reading order, see [`docs/examples/README.md`](../docs/examples/README.md).
