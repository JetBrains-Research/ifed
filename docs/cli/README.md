# CLI reference

[IFED](../../README.md) / [Docs](../README.md) / CLI

`ifed` is the primary interface for managing federated computation tasks.

## Installation

First-time install:

```bash
curl -fsSL https://raw.githubusercontent.com/JetBrains-Research/ifed/main/tool/install.sh | sh
```

The script selects the newest published `tool-v<version>` GitHub Release, verifies the archive checksum, places `ifed` on your `PATH`, and records the version under `~/.local/ifed/`. After install, `ifed --help` lists every command.

To pin a specific version, see [upgrade](upgrade.md).

## Commands

| Command   | Description                                                                                                  |
|-----------|--------------------------------------------------------------------------------------------------------------|
| [login](login.md)     | Sign in with Google for CLI and Python SDK access.                                             |
| [server](server.md)   | Start a local IFED server (driver + assigner + embedded Temporal).                              |
| [agent](agent.md)     | Start an agent against a server. Includes log-sharing flags and GPU-agent options.              |
| [task](task.md)       | Create, run, test, and monitor federated tasks. Subcommands: `kotlin`, `pytorch`, `run`, `play`, `status`, `logs`. |
| [data](data.md)       | Manage typed datasets. Subcommands: `new`, `store`, `list`, `info`, `read`.                     |
| [browse](browse.md)   | Count available agents on a server by population, version, engine, GPU, OS.                     |
| [upgrade](upgrade.md) | Upgrade the IFED tool or install a pinned version.                                            |

## Choosing a server

Four commands talk to a server — `task run`, `task status`, `agent`, `browse`. Each takes `-s` /
`--server`. It defaults to `prod` (`https://ifed.jbf.app`), so a bare `ifed task run my_task`
submits a real task to production. [`ifed agent`](agent.md) is the exception: it has no default,
because an agent joins a fleet and takes real work, so the fleet must be named.

| Value | Target |
|-------|--------|
| `prod` | `https://ifed.jbf.app` — the default. |
| `stgn` | `https://stgn.ifed.jbf.app`. |
| a URL | Any driver/assigner endpoint, e.g. `http://localhost:15004`. |
| `simulation` | A whole stack run locally: embedded Temporal plus the agents in `simulation.yaml`. Accepted by [`ifed task run`](task.md#task-run) only. |

Use `--server simulation` while you develop a plan; switch to `stgn` or `prod` when it works.

Two more aliases, `dev` and `docker`, point at a locally running stack. They are rejected unless `IFED_DEV_MODE=1` is set — see [docker-compose](../deploy/docker-compose.md).

## See also

- [Tasks: running](../tasks/running.md) — task-level workflow.
- [Tasks: viewing results](../tasks/viewing-results.md) — `export`/`--output`, `status`, `--resume`.
