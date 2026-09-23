# Custom objectives and reference models

[Docs](../../README.md) / [PyTorch](README.md) / Custom objectives

IFED can run custom tensor losses over distributed data. It does not supply a complete PPO, DPO, DRPO or KTO training system: rollout collection, preference data, reward construction and algorithm-specific validation remain part of your application.

## Choose the extension point

| Need | Use |
|---|---|
| A custom loss over predictions and labels | `build_train(loss=...)` |
| Extra per-row values, such as advantages or old log probabilities | Return extra source tensors and read them through the loss's `data: Rows` argument |
| A fixed reference network | Freeze its parameters and keep it in the model; see [existing weights](external-weights.md) |
| State or decisions between iterations | [Sessions](sessions.md) or [custom callbacks](server-callbacks.md) |
| Preprocessing that uses the current agent model | An advanced [custom model](custom-models.md); a builder `Source` does not automatically receive current trainable weights |

Auxiliary tensors must stay aligned with inputs and labels. A quantity computed once before local training remains fixed through those local epochs; recompute inside the forward/loss path if your algorithm needs current values instead.

## Runnable examples

The [custom-state project](../../../examples/pytorch-custom-state/README.md) contains small preference-loss and custom-state demonstrations. They exercise frozen references, parameter exchange and aggregation using toy data. Treat them as API examples, not validated production implementations of the named RL algorithms.

Start with the [custom-loss guide](model.md#choose-the-loss), then add the state and data handling your objective requires. Validate the objective on a local baseline before distributing it.
