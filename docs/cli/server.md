# `ifed server`

[IFED](../../README.md) / [Docs](../README.md) / [CLI](README.md) / server

Starts a standalone IFED server with embedded Temporal, Driver, and Assigner — no Docker or external services needed. Useful for local development.

## Usage

```bash
# Auto-selected port
ifed server

# Specific port
ifed server --port 8080

# Persistent working directory
ifed server --work-dir ./my-server-data

# Debug logging
ifed server --debug
```

The server prints its URL on startup. Press Ctrl+C to stop. Without `--work-dir`, a temp directory is used and cleaned up on exit.

`ifed server` is long-lived: you point real `ifed agent` processes and `ifed task run --server <url>` at it. To run a task and its agents together in one shot with no standing server, use `ifed task run --server simulation` instead.

## Flags

| Option       | Default  | Description                               |
|--------------|----------|-------------------------------------------|
| `--port, -p` | auto     | HTTP server port (`0` = auto-select).     |
| `--work-dir` | temp dir | Working directory for artifacts and state.|
| `--debug`    | `false`  | Enable debug logging on stdout.           |

## See also

- [`ifed agent`](agent.md) — connect an agent to a running server with `--server <url>`.
- [Tasks: running](../tasks/running.md) — submit tasks to a running server with `--server <url>`.
- [Architecture](../dev/architecture.md) — what's actually started.
