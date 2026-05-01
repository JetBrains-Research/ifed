# Multi-dataset

[IFED](../../README.md) / [Docs](../README.md) / [Features](../../README.md#features) / Multi-dataset

Models can declare more than one dataset by giving each its own typed parameter on `forward()` / `loss()`. The compiler inspects the signature and wires the per-dataset binding automatically — no `inputs=[...]` config.

## How to use

### PyTorch

Type-annotate each parameter with a `Dataset` subclass:

```python
class MultiInputModel(nn.Module):
  def forward(self, iris: Iris, self_test: SelfTest) -> torch.Tensor:
    x = torch.cat([
      iris.sepal_length.unsqueeze(1),
      iris.sepal_width.unsqueeze(1),
      ...
    ], dim=1)
    return self.fc2(torch.relu(self.fc1(x)))

  def loss(self, output, iris: Iris, self_test: SelfTest) -> torch.Tensor:
    weight = self_test.count.float()
    return (F.cross_entropy(output, iris.species.long(), reduction='none') * weight).mean()
```

### Kotlin

`federate()` takes one `Sequence<XxxRecord>` per dataset:

```kotlin
fun federate(
  state: AgentState,
  irises: Sequence<IrisRecord>,
  selfTests: Sequence<SelfTestRecord>,
): AgentState {
  val pairs = irises.zip(selfTests)
  return AgentState(weighted = pairs.sumOf { (i, s) -> i.score * s.count.toDouble() })
}
```

Records across datasets are matched index-wise — the agent must guarantee `iris[i]` corresponds to `self_test[i]`.

## Examples

- [pytorch-multi-dataset](../../examples/pytorch-multi-dataset/README.md) — Iris features for the model, SelfTest count as a per-sample loss weight.
- [kotlin-multi-dataset](../../examples/kotlin-multi-dataset/README.md) — multi-`Sequence<Record>` parameter on the Kotlin side.

## Reference

- [PyTorch datasets](../tasks/pytorch/datasets.md) — declaring `Dataset` subclasses.
- [Kotlin datasets](../tasks/kotlin/datasets.md) — the `<Name>Record` convention.
- [task.yaml](../tasks/task-yaml.md#datasets) — listing required datasets.

## See also

- [Virtual datasets](virtual-datasets.md) — derive one dataset from another.
- [Reinforcement learning](reinforcement-learning.md) — `preprocess()` also accepts multiple datasets.
