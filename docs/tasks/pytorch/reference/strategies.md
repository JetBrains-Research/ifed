# Strategies and agent schema

[PyTorch](../README.md) / [Reference](../sdk-reference.md) / Strategies

Migration: replace `max_skipped=` with `max_skipped_share=` in `FedAvg`, `FedSgd`,
`MetricAgg`, and `weighted_fedavg` calls, and use `.max_skipped_share` for strategy
attributes. This is a breaking rename; values and defaults are unchanged.

## `FedAvg`

`FedAvg(*, weighted=True, max_skipped_share=0.5, optimizer=Optimizer.Sgd(), local_epochs=1)` averages trained parameters. The default optimizer is a fresh instance per strategy.

`weighted=True` weights by overall `n`; for builder training this counts rows in the first input dataset before preprocessing/holdout, once per iteration. `weighted=False` gives each usable agent equal weight. Zero-row contributions are skipped in either mode.

Unusable contributions are skipped as a whole, including their metrics. Checks include non-finite values, invalid counts, parameter shape/dtype/name mismatches and metric schema or histogram-boundary mismatches. `max_skipped_share` is the allowed skipped share in `[0, 1]`; an iteration always fails if no usable contributions remain.

## `FedSgd`

`FedSgd(seed=None, *, lr=0.5, weighted=False, max_skipped_share=0.5)` averages gradients and applies one server SGD step. `build_train` supplies the initial trainable weights when `seed` is omitted. It uses no local optimizer and one local epoch. Unlike FedAvg, equal-agent weighting is the default.

With `build_train`, each agent sends the mean gradient over its training rows, including a correctly weighted final partial batch. Its `n` counts rows actually trained on, after preprocessing and holdout. `weighted=True` therefore weights agents by their training counts. Custom loss functions must return a scalar batch mean.

Recompile existing builder plans to use this normalization. Older compiled plans sum batch-average gradients, making their update scale depend on batch count; learning rates tuned for that behavior may need adjustment. Existing agents can run the recompiled plans. Handwritten model `loss()` and `dump()` methods still own their gradient scaling.

## `MetricAgg`

`MetricAgg(*, max_skipped_share=0.5)` pools metrics without model parameters. It is the default for `build_evaluate`. Invalid contributions follow the same skip budget; no valid result means failure.

## Custom strategies

A builder strategy supplies `init()`, `prepare(state)`, `aggregate(agent_states, *, agent_schema)` and `finalize(aggregate, inter_state)`. Training also reads `optimizer` and `local_epochs`. The standard state types are exported as `ServerState`, `AgentState`, `AggrState` and `InterState`.

Subclass a built-in strategy when only one phase changes. For a different state layout, use an explicit [Plan and callbacks](../server-callbacks.md).

## `AgentSchema`

`AgentSchema(state_type, params=None, metrics={})` describes a contribution's declared structure. Builders construct it; callers normally do not supply it.

| Field | Meaning |
|---|---|
| `state_type` | The type returned by the model's `dump()` and accepted by aggregation. |
| `params` | Mapping from parameter name to `(shape_tuple, torch.dtype)`. `None` means unspecified; an empty mapping expects no parameters. |
| `metrics` | Unprefixed names mapped to scalar reductions (`sum`, `avg`, `min`, `max`), histogram boundary tuples, or `None` for a histogram without declared boundaries. |

`Plan` checks agreement between declared state types and passes the schema to an aggregate callback that accepts the `agent_schema` keyword. Built-in strategies require it. The schema follows the contribution, not a concrete metrics or strategy class.

For custom plans, annotations infer the output-state type only; supply richer constraints with `Plan(..., agent_schema=schema)`. The `load()` input type describes the opposite direction and can differ from the `dump()` output. Structural type errors can fail during decoding before contribution filtering.

Standalone [aggregation helpers](metrics.md#server-side-aggregation) have their own validation contracts; they are not substitutes for all built-in strategy checks.
