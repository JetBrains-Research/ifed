# Text tokenization and traced models

An `ifed.Source` holds a native tokenizer and binds `input_ids` and `attention_mask` to a traced Hugging Face BERT classifier. The tiny randomly initialized model and checked-in tokenizer need no pretrained download. Inline text rows exercise two string fields. A session reads held-out metrics after each iteration.

The two BERT encoder layers share their query-projection weight:

```python
bert.bert.encoder.layer[1].attention.self.query.weight = bert.bert.encoder.layer[0].attention.self.query.weight
```

IFED transfers and updates this shared parameter once, under its first name
(`bert.encoder.layer.0.attention.self.query.weight`). Both layers use the updated
weight on every round. Other parameters remain independent.

## Run

From this directory:

```bash
uv sync
uv run python reviews.py --server local
```

For a local simulation:

```bash
./run.sh simulation
```

For an existing federation, pass a server URL in place of `local`. Its agents must provide the declared datasets. `IFED_POPULATION` defaults to `/hive`.

Tracing can bake device constants into the graph. This example traces on the selected local device; remote runs trace on CPU and request CPU execution (`gpu=False`). Remote `--gpu` is rejected. Returning the traced model's weights to CPU for serialization does not change its captured device choices. A trace built for CPU is not guaranteed to run on MPS or CUDA, or vice versa; task writers must test each intended backend. See [traced network portability](../../docs/tasks/pytorch/gpu.md#traced-network-portability).

Use `.eval()` before tracing so dropout is disabled.

## Attach and continue

```bash
uv run python reviews.py --server https://ifed.example.org --iterations 1 --no-cancel-on-exit
# Copy the printed task ID, then continue to a total of three successful iterations:
uv run python reviews.py --server https://ifed.example.org --attach-to TASK_ID --iterations 3
```

`--no-cancel-on-exit` leaves the remote session open, including when waiting is interrupted.
Normal exit after the last successful step completes the remote task and leaves one final
`Completed` summary. Exceptions leaving the session block cancel the task instead.
The script builds its local plan and passes `attach_to` to `ifed.session`. Attachment uses
that plan to decode state and follows an in-flight iteration before starting the next.
The remote task keeps its submitted plan.
`--iterations` is the total desired successful iteration count. The attached run closes the session
when it exits unless `--no-cancel-on-exit` is supplied again. A failed or cancelled latest iteration
is reported by `result()`; the SDK permits a subsequent `step()` to retry from the last success.
The server must include the attachment endpoint. Local execution does not support attachment.

## Progress in a notebook

`ifed.session(plan, store)` uses `progress="auto"`: one live card in the cell that opens
it, reused by every `run.step().result()`. The same code shows a progress line on an
interactive terminal. Pass `progress=True` for stderr status lines in redirected scripts,
or `progress=False` when using your own iteration display, such as `tqdm.auto.trange`.
Progress updates while each step runs; a Future timeout only stops waiting.
