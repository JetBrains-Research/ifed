# `ifed browse`

[IFED](../../README.md) / [Docs](../README.md) / [CLI](README.md) / browse

Instant stats over the agents a server can assign **right now**. Use it before submitting a task to check that enough matching agents are connected — and how they break down by population, version, engine, GPU, and OS.

```bash
ifed browse prod
```

`browse` counts **available (idle) agents only**. Agents currently mid-task are not in the assigner's registry and are not counted, so the totals are a floor on capacity, not a census of every agent that exists.

## Usage

```bash
# All available agents on a remote server (`prod` / `stgn` are built-in aliases; any URL also works)
ifed browse prod
ifed browse stgn
ifed browse http://localhost:15005

# Narrow to a population subtree
ifed browse prod --population /jetbrains/nightly

# Agents that can run PyTorch, on a GPU, on Linux
ifed browse prod --engine pytorch --gpu --os linux

# Agents in a version range
ifed browse prod --version 1.4.*

# Agents running a specific PyTorch bridge build (set membership), in a runtime range
ifed browse prod --engine pytorch:9f3a1c,pytorch:a2b4 --runtime-version 2.*
```

The first argument is the server endpoint (positional, required). Filters are optional and combine with AND.

## Flags

| Argument/option | Description                                                                 |
|-----------------|-----------------------------------------------------------------------------|
| `server`        | Server endpoint (positional, required). `prod` / `stgn` alias to the hosted clusters; any URL works. |
| `--population`  | Population to scope to. Hierarchical — `/jetbrains` matches `/jetbrains/nightly`, expanded the same way the assigner matches. |
| `--version`     | Version range spec: exact (`1.4.0`), wildcard (`1.4.*`), open (`1.2.3..`), or closed range (`1.2.3..1.5.0`). |
| `--engine`      | Engine the agent can run: `pytorch` or `kotlin`. Pin a PyTorch bridge build by appending its id — `pytorch:9f3a1c` — and comma-separate for a set: `pytorch:9f3a1c,pytorch:a2b4` (an agent matches if its bridge is any of them). |
| `--runtime-version` | IFED agent runtime version range (`versions/agent.json`). Same syntax as `--version`. |
| `--gpu`         | Require a GPU.                                                              |
| `--os`          | Operating system, e.g. `linux`, `darwin`.                                  |
| `--arch`        | CPU architecture, e.g. `x86_64`, `aarch64`.                                |

The filter fields mirror agent matching in [`task.yaml`](../tasks/task-yaml.md) — a `browse` that returns agents is a quick proxy for "a task with these requirements would find someone to run on."

## Output

A table broken down per dimension, with a final total. When any filter is set, a `filter:` line precedes the table.

```
filter: engine=pytorch
┌─────────────────┬────────────────┬───────┐
│                 │ value          │ count │
├─────────────────┼────────────────┼───────┤
│ population      │ us/east        │     3 │
│                 │ eu/west        │     2 │
├─────────────────┼────────────────┼───────┤
│ version         │ 1.4.0          │     5 │
├─────────────────┼────────────────┼───────┤
│ engine          │ kotlin         │     4 │
│                 │ pytorch:9f3a1c │     2 │
├─────────────────┼────────────────┼───────┤
│ runtime-version │ 2.1.0          │     5 │
├─────────────────┼────────────────┼───────┤
│ gpu             │ no             │     3 │
│                 │ yes            │     2 │
├─────────────────┼────────────────┼───────┤
│ os              │ linux          │     4 │
│                 │ darwin         │     1 │
├─────────────────┼────────────────┼───────┤
│ total           │                │     5 │
└─────────────────┴────────────────┴───────┘
```

PyTorch `engine` rows carry the bridge id inline as `pytorch:<bridge>` (one row per distinct bridge build); an agent reporting no bridge shows plain `pytorch`.

Reading the table:

- **`total`** is the count of distinct available agents matching the filter.
- **`engine` counts are not mutually exclusive** — an agent that can run both engines is counted under `kotlin` *and* its `pytorch:<bridge>` key, so engine rows can sum to more than `total`.
- Every other dimension partitions the matched agents, so its rows sum to `total`.
- Rows within a dimension are sorted by count descending.

Output is piped-friendly: bold styling is applied only on an interactive terminal, so redirecting or piping yields plain text.

### Replica warning

The assigner runs as multiple replicas, each holding its own slice of connected agents. `browse` scatter-gathers across all replicas and merges the counts. If a replica can't be reached, a warning is printed and the totals are an undercount:

```
warning: reached only 1/3 replicas — counts may be undercounted
```

## Authentication

`browse` is a human-facing command and authenticates with your OIDC identity (the same login flow as `task`), not an agent credential. On first use against a hosted cluster it will prompt you to sign in; the token is cached and refreshed automatically.

## Limitations

- **No `--dataset` filter.** Agents do not report their dataset inventory to the assigner today, so you can't yet ask "who has dataset X". Filter by population/version/engine/hardware instead.
- **Idle agents only**, as above — counts move as agents pick up and finish work.

## See also

- [task.yaml](../tasks/task-yaml.md) — the requirements `browse` mirrors (population, version, hardware).
- [`ifed agent`](agent.md) — what registers an agent as available in the first place.
- [Glossary](../glossary.md) — `Population`, `Assigner`, `AgentRegistry`.
