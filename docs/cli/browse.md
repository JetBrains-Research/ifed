# `ifed browse`

[IFED](../../README.md) / [Docs](../README.md) / [CLI](README.md) / browse

Instant stats over the agents a server can assign **right now**. Use it before submitting a task to check that enough matching agents are connected — and how they break down by population, version, engine, GPU, and OS.

```bash
ifed browse
```

`browse` counts **available (idle) agents only**. Agents currently mid-task are not in the assigner's registry and are not counted, so the totals are a floor on capacity, not a census of every agent that exists.

## Usage

```bash
# All available agents on production (the default server)
ifed browse

# Another server: `stgn` is a built-in alias; any URL also works
ifed browse --server stgn
ifed browse --server http://localhost:15005

# Narrow to a population subtree
ifed browse --population /jetbrains/nightly

# Agents that can run PyTorch, on a GPU, on Linux
ifed browse --engine pytorch --gpu --os linux

# Agents in a version range
ifed browse --version 1.4.*

# Agents running a specific PyTorch bridge build (set membership), in a runtime range
ifed browse --engine pytorch:9f3a1c,pytorch:a2b4 --runtime-version 2.*

# Agents holding a dataset — any version, then one pinned version
ifed browse --dataset Iris
ifed browse --dataset Iris:aabbccdd11223344

# Agents holding BOTH datasets
ifed browse --dataset Iris --dataset Labels

# Add each selected dataset's schema below the tables, as a table or as plan code
ifed browse --dataset Iris --describe plain
ifed browse --dataset Iris --describe pytorch
```

Every argument is optional. Without `--server`, `browse` targets production. Filters combine with AND.

## Flags

| Option          | Description                                                                 |
|-----------------|-----------------------------------------------------------------------------|
| `--server`, `-s` | Server endpoint, default `prod`. `prod` / `stgn` alias to the hosted clusters; any URL works. `simulation` is not accepted — it only exists for [`ifed task run`](task.md#task-run). |
| `--population`  | Population to scope to. Hierarchical — `/jetbrains` matches `/jetbrains/nightly`, expanded the same way the assigner matches. |
| `--version`     | Version range spec: exact (`1.4.0`), wildcard (`1.4.*`), open (`1.2.3..`), or closed range (`1.2.3..1.5.0`). |
| `--engine`      | Engine the agent can run: `pytorch` or `kotlin`. Pin a PyTorch bridge build by appending its id — `pytorch:9f3a1c` — and comma-separate for a set: `pytorch:9f3a1c,pytorch:a2b4` (an agent matches if its bridge is any of them). |
| `--runtime-version` | IFED agent runtime version range (`agent/VERSION`). Same syntax as `--version`. |
| `--gpu`         | Require a GPU.                                                              |
| `--os`          | Operating system, e.g. `linux`, `darwin`.                                  |
| `--arch`        | CPU architecture, e.g. `x86_64`, `aarch64`.                                |
| `--dataset`     | Only agents holding this dataset: `Name` matches any version, `Name:version` pins one. Repeatable — an agent must hold every one you name. |
| `--describe`    | Also print each selected dataset's schema, below the tables: `plain`, `kotlin`, or `pytorch`. Requires at least one `--dataset`. |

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

### Datasets

Datasets the matched agents hold are listed in a second table, one row per `name` + `version`. Names are
sorted alphabetically, and a name holding several versions is written once, with its versions below it in
count-descending order:

```
┌───────────────────────────┬─────────┬───────┬───────────┐
│ Datasets                  │ Version │ Count │ Schema    │
├───────────────────────────┼─────────┼───────┼───────────┤
│ InlineCompletionV2Session │ v3      │     5 │ truncated │
│                           │ v2      │     1 │ truncated │
│ SpellCheckerHits          │ v1      │     2 │           │
└───────────────────────────┴─────────┴───────┴───────────┘
```

`Count` is how many matched agents hold that dataset. The `Schema` column only appears when some dataset is
marked `truncated`: the agents hold it, but could not describe it within the descriptor limits (a schema of at
most 5000 fields, and at most 1 MB of schemas per agent). Such a dataset is still selectable with `--dataset`,
and a task can still run on it — only `--describe` has nothing to show, and says so instead of failing.

### Replica warning

The assigner runs as multiple replicas, each holding its own slice of connected agents. `browse` scatter-gathers across all replicas and merges the counts. If a replica can't be reached, a warning is printed and the totals are an undercount:

```
warning: reached only 1/3 replicas — counts may be undercounted
```

## Authentication

Use [`ifed login`](login.md) to sign in explicitly or replace revoked credentials.

`browse` is a human-facing command and authenticates with your OIDC identity (the same login flow as `task`), not an agent credential. On first use against a hosted cluster it will prompt you to sign in; the token is cached and refreshed automatically.

## Limitations

- **Idle agents only**, as above — counts move as agents pick up and finish work.
- **Dataset versions are opaque.** An agent reports its own version token, so `--dataset Name:version` is an exact string match; there is no range syntax as there is for `--version`.
- **Schemas are majority-voted.** When agents disagree about a dataset's fields, `--describe` reports the schema most of the matching agents share.
- **A very wide dataset may have no schema at all.** It shows as `truncated` (see [Datasets](#datasets)) and `--describe` prints a note in place of its fields.

## See also

- [task.yaml](../tasks/task-yaml.md) — the requirements `browse` mirrors (population, version, hardware).
- [`ifed agent`](agent.md) — what registers an agent as available in the first place.
- [Glossary](../glossary.md) — `Population`, `Assigner`, `AgentRegistry`.
