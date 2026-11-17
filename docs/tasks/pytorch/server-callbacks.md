# Customize server callbacks

[Docs](../../README.md) / [PyTorch](README.md) / Server callbacks

Builders supply the standard callbacks. Write your own when you need a different state layout or aggregation rule; the [custom counter](custom-models.md) is a complete small example.

## State flow

```mermaid
flowchart LR
    S[Server state] --> P[prepare]
    P --> A[Agent input]
    P --> I[Server-only scratch]
    A --> C[Agent computation]
    C --> G[aggregate]
    G --> R[Aggregated state]
    R --> F[finalize]
    I --> F
    F --> N[Next server state]
```

| Callback | Contract |
|---|---|
| `init() -> ServerState` | Produce the initial state locally before task execution. |
| `prepare(state) -> Tuple[AgentState, InterState]` | Select the state to send and the scratch value to retain for finalization. |
| `aggregate(states: List[AgentState]) -> AggrState` | Combine this iteration's contributions. |
| `finalize(aggr, inter) -> ServerState` | Produce the next iteration's state. |

State names are yours. Annotated `NamedTuple` types describe their structure. Only agent input and contributions cross the agent boundary; the scratch value remains on the server during that iteration.

## Wire an explicit plan

Given a custom model and the four functions:

```python
plan = ifed.Plan(
    model=MyModel, init=init, prepare=prepare,
    aggregate=aggregate, finalize=finalize,
)
```

Pass this plan to `submit` or `session`. Functions can live in separate Python modules; import them explicitly. IFED does not need to discover them by scanning your task directory.

## Customize a built-in strategy

When the standard state fits, subclass `FedAvg`, `FedSgd` or `MetricAgg` and override only the phase you need. An aggregate override should accept the required `agent_schema` keyword and pass it on when delegating to the built-in aggregate method. See [strategies](reference/strategies.md).

Custom aggregation must decide how to handle unusable contributions. Reusing a low-level averaging function does not automatically apply every built-in strategy check.

## Callback constraints

Callbacks run as Python on the executor; TorchScript restrictions apply to agent methods, not these callbacks. Keep imports at module scope, and avoid dependencies on local files, open connections or runtime packages available only on your laptop. See [dependencies](dependencies.md).

Both `from ifed import MetricsBundle` and `import ifed` followed by `ifed.MetricsBundle` are supported. Packaging includes only the SDK attributes used by callbacks and their helpers. Import aliases such as `import ifed as sdk`, nested SDK modules, and `getattr(ifed, "MetricsBundle")` with a literal name work too. For computed attribute names, module introspection, or passing SDK modules to other functions, import the required names explicitly at module scope instead.

Keep SDK module references directly in function globals or closure variables. Capturing an SDK module in a default argument, class or instance attribute, or container is rejected during packaging. If a separate helper module imports the SDK, use `from helpers import pool` in the plan rather than `import helpers; helpers.pool(...)`, so packaging can inspect the helper's SDK accesses without copying its entire module. Remote client objects from `ifed.remote` cannot be bundled.

Keep `init` reproducible and free of external actions: it supplies the initial state of a new plan. Attaching to a task uses its saved state instead of rerunning initialization.

## Tracing during simulation

Use local execution to inspect callback failures quickly. In repository simulation, callback output is in the simulator/executor logs; the launcher prints log tails on failure. Production diagnostics depend on the deployment's log access. Save user results after `task.result()` in your script.

For compilation, callback packaging and state formats, see [engine development](../../dev/pytorch-engine.md).
