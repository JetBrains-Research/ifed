# Execution modes

[IFED](../../README.md) / [Docs](../README.md) / [Features](README.md) / Execution modes

Same plan, three ways to run it: a single iteration in one process for quick iteration, a full local simulation with embedded Temporal and simulated agents, or submission to a real cluster with real agents.

## How to use

```bash
# Single iteration — runs the plan's test() in eager mode, no infrastructure.
ifed task test my_task

# Full simulation — embedded Temporal + N simulated agents in one process.
ifed task run my_task

# Remote — submit to a running IFED server; real agents pick it up.
ifed task run my_task --server https://stgn.ifed.jbf.app
```

`ifed task test` calls the plan's `test()` function, which runs `init` → `prepare` → `federate` → `aggregate` → `finalize` end-to-end against synthetic data without Temporal or Docker. Lowest-overhead way to catch logic bugs.

`ifed task run` (no `--server`) drives a single-process simulation backed by an embedded Temporal worker and an `AgentHive` spawning N agents from `simulation.yaml`. Best for development and CI.

`ifed task run --server URL` submits the task to a running cluster. Real agents poll the assigner, get matched, run their phase, return results. Optional `--no-wait` returns immediately; `task wait <task-id>` resumes blocking later.

## Example

Any example — try `ifed task test ./examples/pytorch-iris-classification` then `ifed task run ./examples/pytorch-iris-classification`.

## Reference

- [`ifed task`](../cli/task.md) — full subcommand reference.
- [Tasks: running](../tasks/running.md) — workflow guide.
- [`ifed server`](../cli/server.md), [`ifed agent`](../cli/agent.md) — for remote execution.

## See also

- [Error reporting](error-reporting.md) — `task wait` live progress + categorized errors.
- [GPU acceleration](gpu.md) — works in all three modes.
