# Pitfalls

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / [PyTorch](README.md) / Pitfalls

A short list of issues that bite first-time plan authors. They share a theme: TorchScript compilation has narrower rules than eager Python.

## Flat layers

The compiler's preamble for `forward()` / `loss()` / `preprocess()` does **not** see custom helper classes. If you build a wrapper module in Python like:

```python
class MyEncoder(nn.Module):           # NOT seen by TorchScript
  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(16, 16)
  def forward(self, x): ...

class MyModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.enc = MyEncoder()           # will fail to script
```

…the script step fails because `MyEncoder` is not a known type at compilation time.

**Fix:** flatten the layers onto the model directly:

```python
class MyModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.enc_fc = nn.Linear(16, 16)
```

The DPO and DRPO examples illustrate this: `policy_fc1`, `ref_fc1`, etc., are kept flat. Use a method on the model (`self._policy_score(...)`) to encapsulate logic instead of a submodule class.

## Shadowing `state()`

`ifed.state` is a class-body descriptor used to declare builder state. If you also have a class-body field named `state` (e.g., `state = field(...)` for an RL observation column), the assignment shadows the imported `state` symbol and breaks every later `counter = state(int)` line.

**Fix:** rename the field. The PPO and DRPO examples use `obs = field(...)` for the same reason.

```python
# WRONG: shadowing
class Experience(Dataset):
  state = field(float, size=4)    # shadows ifed.state!
  action = field(int)
  counter = state(int)            # NameError: state is now a Field

# RIGHT: rename
class Experience(Dataset):
  obs = field(float, size=4)
  action = field(int)
  counter = state(int)
```

## Class constants don't round-trip TorchScript

A class-level constant like:

```python
class Model(nn.Module):
  beta = 0.1                       # class attribute
```

does not round-trip cleanly through `torch.jit.script`. The scripted module won't preserve it.

**Fix:** set it as an instance attribute in `__init__` with an explicit type:

```python
class Model(nn.Module):
  def __init__(self):
    super().__init__()
    self.beta: float = 0.1
```

## Multi-dataset batch alignment

When `forward()`/`loss()`/`preprocess()` consume multiple datasets, the agent slices each dataset by the **same** batch indices. Records are aligned positionally — `data1[i]` corresponds to `data2[i]`.

**Implication:** the datasets must have the same number of records on the agent. If they don't, the C++ training loop truncates to the smallest, silently dropping rows past that point. Plan accordingly:

- For physical datasets, ensure both reach the agent with matching counts.
- For virtual datasets, ensure your generators / transformers produce the same number of records.
- For RL `preprocess()` with multiple datasets, pre-aggregate them upstream so per-record alignment is structurally guaranteed.

## TorchScript-friendly tensor shapes

Common surprise: `data.field_name` is a `[batch_size]` tensor for scalar fields, not a `[batch_size, 1]` column. If your model wants a column, `unsqueeze(1)` or `view(-1, 1)` explicitly:

```python
x = torch.cat([
  data.sepal_length.unsqueeze(1),    # [B] -> [B, 1]
  data.sepal_width.unsqueeze(1),
  data.petal_length.unsqueeze(1),
  data.petal_width.unsqueeze(1),
], dim=1)
```

For vector fields declared with `field(float, size=N)`, you get `[batch_size, N]` directly — no unsqueeze needed.

## `int64` for class labels

Cross-entropy / NLL losses require `int64` targets. The PyTorch engine stores `field(int)` as `int64`, but `.long()` casts cost nothing and make the intent explicit:

```python
return torch.nn.functional.cross_entropy(output, data.species.long())
```

## See also

- [Model](model.md) — TorchScript constraints in detail.
- [Datasets](datasets.md) — `field` / `state` semantics.
- [Virtual datasets](virtual-datasets.md) — builders share these constraints.
- [RL recipes](rl-recipes.md) — `preprocess()` patterns.
