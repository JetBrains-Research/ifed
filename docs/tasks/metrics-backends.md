# Training metrics backends

[IFED](../../README.md) / [Docs](../README.md) / [Tasks](README.md) / Metrics backends

Choose a reporting backend when you want to send a remote task's metrics to a service. This is separate from the metrics in the task's result: a PyTorch plan can still return `state.metrics` when no reporting backend is selected. It is also separate from [Prometheus and Grafana service monitoring](../deploy/monitoring.md#metrics).

| Backend | What it does | Where to view it |
|---|---|---|
| `trackio` | Sends scalar and histogram metrics to the deployment's configured Trackio server or Space. | Open the task's metrics link when the deployment provides one. |
| `stdout` | Logs the number of scalars and histograms received for each task step and slot. It does not log their values. | Meter service logs; there is no dashboard. |

Omit the reporting setting to disable remote metric pushes. TensorBoard is not an IFED reporting backend, but you can [write TensorBoard files locally](#export-to-tensorboard-locally). Selecting an unknown backend fails when IFED tries to push metrics. A deployment must configure Trackio before tasks can use `trackio`; `stdout` is always available on a deployed meter service.

## PyTorch

Pass the backend to `ifed.submit()` or `ifed.session()` with a `FederatedDatastore`:

```python
store = ifed.FederatedDatastore(server="https://ifed.example.org", population="/hive", cardinality=2)
with ifed.submit(plan, store, iterations=5,
                 metrics="trackio", metrics_project="iris-demo") as task:
    print(task.metrics_url)
    state = task.result()
```

The optional `metrics_project` groups runs in Trackio. If omitted, IFED derives it from the plan name. Each task uses its task ID as the Trackio run name. `task.metrics_url` is available only when the server has a Trackio UI URL configured. Scripts using `ifed.cli.run()` can set the same options with `--metrics trackio --metrics-project iris-demo`.

`metrics=` here selects a destination. To publish values, call `ifed.server.push_metrics()` from a server callback. For example, a training strategy can publish its final state after each iteration:

```python
from ifed.server import push_metrics

class Reporting(ifed.FedAvg):
    def finalize(self, aggr_state, inter_state):
        state = super().finalize(aggr_state, inter_state)
        push_metrics(state.metrics)
        return state
```

Pass `strategy=Reporting(...)` to `build_train()`. The [binary evaluation example](../../examples/pytorch-evaluate/README.md) has a complete reporting strategy. The `metrics=` argument to `build_train()` or `build_evaluate()` instead declares which values the plan accumulates; see [evaluate during training](pytorch/metrics.md). `LocalDatastore` has no remote driver and rejects reporting options; read local metrics from `task.result()`.

## Export to TensorBoard locally

PyTorch's `SummaryWriter` can write the returned scalar metrics as TensorBoard event files. Use a session to capture every iteration, whether the datastore is local or remote:

```python
from torch.utils.tensorboard import SummaryWriter

with SummaryWriter("runs/ifed") as writer:
    with ifed.session(plan, store) as session:
        for step in range(5):
            state = session.step().result()
            for name, value in state.metrics.scalars.items():
                writer.add_scalar(name, value, step)
```

Install TensorBoard in the Python environment running this script, then open the files with `tensorboard --logdir runs/ifed`. For a single `submit()` result, you can write its final state's scalars the same way; it does not contain a history of prior iterations. This local export does not require `metrics="trackio"` or `metrics="stdout"`.

## Kotlin CLI tasks

Set the backend in the task directory's `task.yaml`:

```yaml
metrics:
  backend: trackio
  project: iris-demo
```

`backend` is required when the `metrics` block is present. `project` is optional and defaults to the task directory name. `ifed task run` prints a metrics link when the server provides one. The current Kotlin engine does not emit metric bundles, so this setting alone produces no values in either backend. The local `--server simulation` stack only registers `stdout`.
