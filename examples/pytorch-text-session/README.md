# Text tokenization and traced models

An `ifed.Source` holds a native tokenizer and binds `input_ids` and `attention_mask` to a traced Hugging Face BERT classifier. The tiny randomly initialized model and checked-in tokenizer need no pretrained download. Inline text rows exercise two string fields. A session reads held-out metrics after each round.

## Run

From this directory:

```bash
uv sync
uv run python reviews.py local
```

For a local server and two agents:

```bash
./run.sh simulation
```

For an existing federation, pass `stgn`, `prod`, or a server URL in place of `local`. Its agents must provide the declared datasets. `IFED_POPULATION` defaults to `/hive`.

Tracing can bake device constants into the graph. This example traces on the selected local device; remote runs trace on CPU and request CPU agents. Use `.eval()` before tracing so dropout is disabled.
