# SDK reference

[Docs](../../README.md) / [PyTorch](README.md) / Reference

Look up a contract here; start with the [quickstart](quickstart.md) or [guides](README.md) for a walkthrough.

| Subject | APIs |
|---|---|
| [Builders](reference/builders.md) | `build_train`, `build_evaluate`, `build_collect`, `Source`, `Mapper`, `Reducer`, `Evaluate`, `Loss` |
| [Execution](reference/execution.md) | `Plan`, datastores, `submit`, `session`, task handles and Future behavior |
| [Datasets](reference/datasets.md) | Dataset constructors, schemas and field descriptors |
| [Columns](reference/columns.md) | Typed column operations and `Tokenizer` |
| [Metrics](reference/metrics.md) | Accumulators, bundles and aggregation helpers |
| [Strategies](reference/strategies.md) | `FedAvg`, `FedSgd`, `MetricAgg`, `AgentSchema` |
| [Custom models](reference/custom-models.md) | `FederatedModel`, `Flow`, optimizer configuration and parameter helpers |

## Plan builders

<a id="build_train"></a>
<a id="build_evaluate"></a>
<a id="build_collect"></a>

See [builders](reference/builders.md) and [execution](reference/execution.md).

## Model

See [custom model contracts](reference/custom-models.md). Builders accept ordinary PyTorch networks.

## Configuration

See [training options](federate-config.md) and [configuration reference](reference/custom-models.md#configuration).

## Datasets

See [datasets and fields](reference/datasets.md).

## Columns

See [column operations](reference/columns.md).

## Tokenizer

See [text preprocessing](text.md) and [tokenizer reference](reference/columns.md#ifedtokenizer).

## Metrics

See [metrics reference](reference/metrics.md).

## Server-side aggregation

See [strategies](reference/strategies.md) and [aggregation helpers](reference/metrics.md#server-side-aggregation).

## Local testing

Use a [local datastore](datasets.md) with `submit` or `session`. Advanced explicit compiler/player entry points are covered in [engine development](../../dev/pytorch-engine.md#local-development).

## Field descriptors

See [field descriptors](reference/datasets.md#field-descriptors).

## Parameter helpers

See [parameter helpers](reference/custom-models.md#parameter-helpers).
