# IFED examples

[IFED](../README.md) / Examples

This directory contains self-contained federated task examples. Every example runs the same way:

```bash
cd examples/<name>
./run.sh play          # single process, no infrastructure
./run.sh simulation    # full local stack
./run.sh docker        # against a local docker-compose stack
./run.sh stgn          # staging
./run.sh prod          # production
```

`run.sh` runs `setup.sh` first when the example has one (data download), then delegates to that
environment's `make` target, so `make simulation` and `./run.sh simulation` do the same thing. It
exits `20` when the example cannot run in that environment — `pytorch-gpu` needs a local GPU, and
`pytorch-workspace` has no `play` runner.

`./test.sh [play] [simulation] [stgn] [prod] [docker]` runs every example through the same
`run.sh`, so any suite failure reproduces with a single `cd` + `./run.sh <env>`.

For the full catalog with feature matrix and reading order, see [`docs/examples/README.md`](../docs/examples/README.md).
