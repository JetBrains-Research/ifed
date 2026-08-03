# `ifed agent`

[IFED](../../README.md) / [Docs](../README.md) / [CLI](README.md) / agent

Starts an agent that connects to a running server and executes federated tasks against a local datastore.

The datastore path is the only positional argument. `--server` is required: an agent joins a
fleet and is assigned real work, so the fleet is never chosen by default. Every other
server-taking command defaults to `prod`; this one does not.

## Usage

```bash
# `prod` / `stgn` are built-in aliases; any URL also works
ifed agent ./my-datastore --server prod
ifed agent ./my-datastore --server stgn
ifed agent ./my-datastore --server http://localhost:8080

# Use a YAML file as the store (creates a temporary datastore)
ifed agent ./datasets.yaml --server stgn

# Specify population and version
ifed agent ./my-datastore --server stgn --population /my/pop --version 252.0.0

# Debug logging
ifed agent ./my-datastore --server stgn --debug
```

The agent polls the server for tasks. Press Ctrl+C to stop. When a `.yaml`/`.yml` is given as store, a temp datastore is created and cleaned up on shutdown.

## Flags

| Argument/option  | Default | Description                                                      |
|------------------|---------|------------------------------------------------------------------|
| `store`          | —       | Datastore directory or datasets YAML file (`.yaml` / `.yml`). Positional, required. |
| `--server`, `-s` | —       | **Required.** Server endpoint. `prod` / `stgn` alias to the hosted clusters; any URL works. `simulation` is not accepted — it only exists for [`ifed task run`](task.md#task-run). |
| `--population`   | `/`     | Population name.                                                 |
| `--version`      | `1.0.0` | Agent version.                                                   |
| `--debug`        | `false` | Enable debug logging on stdout.                                  |

## Log sharing

Agents can forward task-scoped logs to the server for centralized debugging. When enabled, log events emitted during task execution are batched and posted to the assigner, which re-emits them as structured JSON. In GCP deployments, those logs flow into Cloud Logging and are queryable via `ifed task logs`.

### Enable

Get a GCP API key ([Console → Credentials](https://console.cloud.google.com/apis/credentials?project=jetbrains-fed-compute), or via `gcloud beta services api-keys create`).

```bash
ifed agent ./my-store --server stgn --share-log --share-log-key <gcp-api-key>

# DEBUG-level forwarding (local console stays at INFO)
ifed agent ./my-store --server stgn --share-log --share-log-key <key> --share-log-level DEBUG
```

The key can also come from the `IFED_LOG_TOKEN` env var:

```bash
export IFED_LOG_TOKEN=<gcp-api-key>
ifed agent ./my-store --server stgn --share-log
```

### Flags

| Flag                | Default | Description                                                |
|---------------------|---------|------------------------------------------------------------|
| `--share-log`       | `false` | Enable sharing.                                            |
| `--share-log-key`   | —       | GCP API key (overrides `IFED_LOG_TOKEN`).                  |
| `--share-log-level` | `INFO`  | Minimum forwarded level (`TRACE`/`DEBUG`/`INFO`/`WARN`/`ERROR`). |

Log sharing is fire-and-forget — failures don't destabilize the agent. Only logs emitted **during task execution** are forwarded; idle/polling logs are not. The local console output level is unaffected.

For internals (Logback appender, MDC scoping, ingest endpoint, oauth-apikey forwardAuth), see [log pipeline](../dev/log-pipeline.md).

## GPU agents

To enable CUDA on Linux:

```bash
ifed agent ./my-store --server http://localhost:8080 --with-cuda
```

macOS Apple Silicon agents detect MPS automatically — no env var needed. See [GPU support](../tasks/pytorch/gpu.md).

## See also

- [`ifed server`](server.md) — start a local server.
- [`ifed task logs`](task.md#task-logs) — read shared logs.
- [Log pipeline](../dev/log-pipeline.md) — how `--share-log` works.
- [GPU support](../tasks/pytorch/gpu.md) — CUDA / MPS setup.
