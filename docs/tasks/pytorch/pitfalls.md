# Common mistakes

[Docs](../../README.md) / [PyTorch](README.md) / Common mistakes

| Symptom | Fix |
|---|---|
| Network input name is missing | A custom source must return the names in `net.forward`; `nn.Sequential` and `nn.Linear` use `input`. See [input binding](reference/builders.md#input-binding). |
| Tensor rows do not match | Filter features, labels and auxiliary tensors together. Every source output needs the same first dimension. |
| Class-label or loss shape error | Use integer labels with cross-entropy and match the output/target shapes described in [losses](model.md#choose-the-loss). |
| File not found when building | Resolve assets from an explicit directory or `Path(__file__)`; see [existing weights](external-weights.md#locate-assets-explicitly). |
| CPU/GPU mismatch in preprocessing | Source runs on CPU, including registered buffers and frozen layers; avoid explicitly creating GPU tensors there. See [devices](gpu.md#preprocessing-stays-on-cpu). |
| Custom module does not compile | Use supported TorchScript operations or provide a suitable traced network. Custom `nn.Module` subclasses are supported; there is no general flat-layer requirement for builder networks. |
| Saved weights have missing keys | Frozen parameters are not returned as updates. Restore them from the original model before loading the trainable result. |
| SDK import fails inside a server callback | Move the import to module scope; see [callback constraints](server-callbacks.md#callback-constraints). |

## Multi-dataset alignment

Separate datasets arrive with independent ordering and row counts. Join by an identity key when rows must correspond; truncating both to the same length does not align them. See [preprocessing](virtual-datasets.md#combine-datasets-explicitly).

## Every agent must report the same metric keys

Return each registered score on every evaluation call, even when zero. Use consistent histogram boundaries. Built-in strategies skip invalid contributions as a whole; they fail when the skip budget is exceeded or none remain. See [metrics](metrics.md#reserved-names).

## `track_avg` counts calls, not records

Builder evaluation supplies row weights for registered averages. When calling low-level `track_avg` directly, its default weight is one per call; pass the batch count explicitly to compute a row-weighted mean. See [metric reference](reference/metrics.md#metrics).

For authentication, remote availability and resource failures, use [troubleshooting](../troubleshooting.md).
