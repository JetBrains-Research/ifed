# Trackio Live Metrics

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Trackio Live Metrics

A binary classifier on the real **Iris** dataset (fetched by each agent from a public URL) that
exercises the SDK's **full metric-collection API** and streams the results **live** to a
[Trackio](https://huggingface.co/docs/trackio) dashboard (a Hugging Face Space). With a `metrics:`
block in `task.yaml`, each round's pooled scalars and ROC histograms — at **every eval stage** —
are pushed from `aggregate()`, and `ifed task run` prints the dashboard URL.

The task is **virginica (species 2) vs the rest**: versicolor and virginica overlap in feature
space, so it is *not* trivially separable — the model learns gradually and AUC settles below 1.0,
so the charts actually move across rounds instead of pinning at a flat 100%.

## What This Demonstrates

- **Real data** — each agent fetches the Iris parquet via a `url:` source (see `simulation.yaml`).
  Iris is species-sorted and the eval split is the contiguous tail, so `source()` **shuffles**
  (class-balanced eval) and **standardizes** (visible convergence) — otherwise the curves are flat.
- **Multiple eval stages** — `evaluate()` runs at `BEFORE_TRAIN | AFTER_EPOCH | AFTER_TRAIN`, so
  every metric appears with a `before_train_` / `after_epoch_{i}_` / `after_train_` prefix
  (`local_epochs=2` ⇒ `after_epoch_0`, `after_epoch_1`).
- **`BinaryMetrics(auc_bins=16)`** — updated in `evaluate()`; tracks the confusion matrix and a
  per-stage `roc_pos`/`roc_neg` score histogram (a **federated ROC** — histograms sum across agents).
- **`aggregate_metrics(...)`** — pools the agents' metrics (scalars reduced by their `_sum`/`_avg`
  suffix, histograms summed) and returns FedAvg weights from the per-agent sample counts.
- **`weighted_fedavg(params, weights)`** — the SDK parameter-averaging helper.
- **`classification_metrics(bundle)`** — derives `accuracy`/`precision`/`recall`/`f1`/`fpr`/
  `roc_auc`/`pr_auc` for each stage.
- **`ifed.server.push_metrics(bundle)` from every server phase** — `aggregate()` streams the pooled
  scalars + ROC histograms; `prepare()` and `finalize()` each push a server-side weight-norm
  diagnostic (`incoming_weight_norm` / `aggregated_weight_norm`). All phases of one round log at the
  **same step**, so a round's dashboard point carries metrics from prepare, aggregate, and finalize
  together (use distinct keys per phase — same-key pushes would double-plot at that step).

## How It Works

The agent reads Iris, derives the binary label, and collects metrics at each stage; the server
pools and publishes them:

```python
class IrisVirginica(FederatedModel):
  def __init__(self):
    super().__init__(flow=Flow.Train(
      optimizer=Optimizer.Sgd(lr=0.02), local_epochs=2,
      evaluate=TrainEvaluate(
        stage=EvalStage.BEFORE_TRAIN | EvalStage.AFTER_EPOCH | EvalStage.AFTER_TRAIN,
        dataset_frac=0.3)), batch_size=8)
    self.fc2 = nn.Linear(8, 1)                 # single logit
    self.metrics = BinaryMetrics(auc_bins=16)  # federated ROC

  def source(self, data: Iris):                # real Iris → binary label
    d = data.tensors()
    label = (d["species"] == 2).float()         # virginica vs the rest
    perm = torch.randperm(label.shape[0])       # Iris is species-sorted; shuffle so the
    out = {}                                    #   contiguous eval-tail split is class-balanced
    for name in ("sepal_length", "sepal_width", "petal_length", "petal_width"):
      col = d[name]
      out[name] = ((col - col.mean()) / (col.std() + 1e-6))[perm]  # standardize → converges visibly
    out["label"] = label[perm]
    return out

  def evaluate(self, output, data, ctx): self.metrics.update(output, data['label'], ctx)
  def dump(self):  return AgentState(params=dump_params(self), metrics=self.metrics.collect())

def aggregate(agent_states):
  import ifed.server
  metrics, weights = aggregate_metrics([s.metrics for s in agent_states])  # pool + FedAvg weights
  metrics += classification_metrics(metrics)                                # derive AUC / P / R / F1
  ifed.server.push_metrics(metrics)                                         # → Trackio, live
  return AggrState(params=weighted_fedavg([s.params for s in agent_states], weights))
```

`task.yaml` opts in:

```yaml
metrics:
  backend: trackio    # → the meter's operator-configured Trackio Space
  # project: my-experiment   # optional; defaults to this task's name
```

## Running

```bash
# Local simulation (fetches the Iris parquet; metrics backend is stdout locally):
ifed task run . --server simulation

# Against a Trackio-configured deployment — prints a "Metrics:" dashboard URL:
ifed task run . --server stgn
```

- The **Space** (`space_id`) and `HF_TOKEN` are **operator-only** config on the `meter` service
  (never task input) — a task only chooses the `backend` and, optionally, the `project`.
- `project` groups runs so you can compare them; each task run is a distinct **run** (the task id).
- Delivery is best-effort — the federated result itself is unaffected if the dashboard is unreachable.

## See also

- [pytorch-parquet-url](../pytorch-parquet-url/) — the `url:` data source used here.
- [pytorch-generator](../pytorch-generator/) — the same federated-ROC metrics written to a local `roc.json`.
- [task.yaml](../../docs/tasks/task-yaml.md) — the `metrics:` block.
