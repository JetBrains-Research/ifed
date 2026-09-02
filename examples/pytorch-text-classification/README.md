# PyTorch: Text Classification

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / PyTorch: Text Classification

Trains a mean-pooled embedding classifier over raw review text. Text is
tokenized **natively** on the agent (no Python) via `ifed.Tokenizer`, an HF
`tokenizer.json` baked directly into `model.pt`.

## What This Demonstrates

- **`ifed.Tokenizer.from_file`**: load an HF `tokenizer.json` in `__init__`; the
  json blob is serialized into `model.pt` — no separate artifact ships to agents.
- **`StringColumn.tokenize`**: `input_ids, attention_mask = data.text.tokenize(self.tok)`
  inside `source()` runs the tokenizer as a native C++ op, returning `[N, max_len]`
  int64 `input_ids` (pad-filled) and a 1/0 `attention_mask` (HF convention).
- **Frozen vocab, federated embedding**: `nn.Embedding(self.tok.vocab_size(), ...)`
  with `padding_idx=self.tok.pad_id()` is a normal federated parameter.

## How It Works

```python
def __init__(self):
  self.tok = ifed.Tokenizer.from_file("tokenizer.json", max_len=32)
  self.emb = nn.Embedding(self.tok.vocab_size(), 16, padding_idx=self.tok.pad_id())

def source(self, data: Reviews) -> Dict[str, torch.Tensor]:
  input_ids, attention_mask = data.text.tokenize(self.tok)
  return {"input_ids": input_ids, "attention_mask": attention_mask, "label": data.label.tensor()}
```

`tokenize(tok, add_special_tokens=True)` honors the tokenizer's post-processor
(e.g. `[CLS]`/`[SEP]`), pads/right-truncates to `max_len`, and emits the `attention_mask`.

## Running

```bash
ifed task play .
ifed task run . --server simulation
```

## See also

- [pytorch-iris-classification](../pytorch-iris-classification/) — numeric features.
- [Off-the-Shelf Encoder](../pytorch-text-session/README.md) — the same tokenization with `build_train()` and a traced HF model.
- [simulation.yaml](../../docs/tasks/simulation-yaml.md) — inline `values:` schema.
