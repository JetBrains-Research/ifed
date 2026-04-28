# CLI reference

[IFED](../../README.md) / [Docs](../README.md) / CLI

`ifed` is the primary interface for managing federated computation tasks.

## Commands

| Command   | Description                                                                                                  |
|-----------|--------------------------------------------------------------------------------------------------------------|
| [server](server.md)   | Start a local IFED server (driver + assigner + embedded Temporal).                              |
| [agent](agent.md)     | Start an agent against a server. Includes log-sharing flags and GPU-agent options.              |
| [task](task.md)       | Create, run, test, monitor, and inspect federated tasks. Subcommands: `kotlin`, `pytorch`, `run`, `test`, `status`, `wait`, `view`, `logs`. |
| [data](data.md)       | Manage typed datasets. Subcommands: `new`, `store`, `list`, `info`, `read`.                     |
| [upgrade](upgrade.md) | Upgrade the IFED tool. Channel selection and version pinning.                                   |

## Installation

See [upgrade](upgrade.md) for the install one-liner and channel selection.

## See also

- [Tasks: running](../tasks/running.md) — task-level workflow.
- [Tasks: viewing results](../tasks/viewing-results.md) — `task view`/`status`/`wait`.
