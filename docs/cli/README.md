# CLI reference

[IFED](../../README.md) / [Docs](../README.md) / CLI

`ifed` is the primary interface for managing federated computation tasks.

## Installation

First-time install (stable channel):

```bash
curl -fsSL https://packages.jetbrains.team/files/p/fed/fedor/ifed/tool/stable/install.sh | sh
```

The script downloads the latest `ifed` binary, places it on your `PATH`, and records the version under `~/.ifed/`. After install, `ifed --help` lists every command.

To install from a different channel (e.g. `beta`) or pin a specific version, see [upgrade](upgrade.md).

## Commands

| Command   | Description                                                                                                  |
|-----------|--------------------------------------------------------------------------------------------------------------|
| [login](login.md)     | Sign in with Google for CLI and Python SDK access.                                             |
| [server](server.md)   | Start a local IFED server (driver + assigner + embedded Temporal).                              |
| [agent](agent.md)     | Start an agent against a server. Includes log-sharing flags and GPU-agent options.              |
| [task](task.md)       | Create, run, test, and monitor federated tasks. Subcommands: `kotlin`, `pytorch`, `run`, `play`, `status`, `logs`. |
| [data](data.md)       | Manage typed datasets. Subcommands: `new`, `store`, `list`, `info`, `read`.                     |
| [browse](browse.md)   | Count available agents on a server by population, version, engine, GPU, OS.                     |
| [upgrade](upgrade.md) | Upgrade the IFED tool. Channel selection and version pinning.                                   |

## Choosing a server

Remote commands take `-s` / `--server` with an HTTP(S) URL. Set `IFED_SERVER` as a shared
default for `task run`, `task status`, `login`, and `browse`. An explicit `--server` wins.
Without either setting, these commands fail with guidance. [`ifed agent`](agent.md)
always requires an explicit `--server` because it joins a fleet and takes work.

| Value | Target |
|-------|--------|
| a URL | Any driver/assigner endpoint, e.g. `https://ifed.example.org`. |
| `simulation` | A whole stack run locally: embedded Temporal plus the agents in `simulation.yaml`. Accepted by [`ifed task run`](task.md#task-run) only. |

Use `--server simulation` while you develop a Kotlin plan; then use your deployment's URL.

Two more aliases, `dev` and `docker`, point at a locally running stack. They are rejected unless `IFED_DEV_MODE=1` is set — see [docker-compose](../deploy/docker-compose.md).

## See also

- [Tasks: running](../tasks/running.md) — task-level workflow.
- [Tasks: viewing results](../tasks/viewing-results.md) — `export`/`--output`, `status`, `--resume`.
