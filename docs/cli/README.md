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
| [server](server.md)   | Start a local IFED server (driver + assigner + embedded Temporal).                              |
| [agent](agent.md)     | Start an agent against a server. Includes log-sharing flags and GPU-agent options.              |
| [task](task.md)       | Create, run, test, and monitor federated tasks. Subcommands: `kotlin`, `pytorch`, `run`, `play`, `status`, `logs`. |
| [data](data.md)       | Manage typed datasets. Subcommands: `new`, `store`, `list`, `info`, `read`.                     |
| [browse](browse.md)   | Count available agents on a server by population, version, engine, GPU, OS.                     |
| [upgrade](upgrade.md) | Upgrade the IFED tool. Channel selection and version pinning.                                   |

## See also

- [Tasks: running](../tasks/running.md) — task-level workflow.
- [Tasks: viewing results](../tasks/viewing-results.md) — `export`/`--output`, `status`, `--resume`.
