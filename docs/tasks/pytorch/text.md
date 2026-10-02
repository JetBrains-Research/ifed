# Prepare text inputs

[Docs](../../README.md) / [PyTorch](README.md) / Text

Put a tokenizer on a `Source` and return token IDs and an attention mask under the names your network accepts.

## Run a small text model

Place a Hugging Face `tokenizer.json` beside your script. You can use the repository's [sample tokenizer](../../../examples/pytorch-text-session/tokenizer.json). In a project with the SDK installed, save the following as `text_demo.py` and run `uv run python text_demo.py`:

```python
from pathlib import Path
import torch
from torch import nn
import ifed


class Reviews(ifed.Dataset):
    text = ifed.String()
    label = ifed.Integer()


class Text(ifed.Source):
    def __init__(self, path: str):
        super().__init__()
        self.tok = ifed.Tokenizer.from_file(path, max_len=16)

    def forward(self, data: Reviews) -> ifed.Rows:
        ids, mask = data.text.tokenize(self.tok)
        return {"input_ids": ids, "attention_mask": mask,
                "label": data.label.tensor()}


class TextNet(nn.Module):
    def __init__(self, vocab: int, pad: int):
        super().__init__()
        self.embedding = nn.Embedding(vocab, 8, padding_idx=pad)
        self.classifier = nn.Linear(8, 2)

    def forward(self, input_ids: torch.Tensor,
                attention_mask: torch.Tensor) -> torch.Tensor:
        embedded = self.embedding(input_ids)
        mask = attention_mask.unsqueeze(-1).to(embedded.dtype)
        pooled = (embedded * mask).sum(1) / mask.sum(1).clamp_min(1.0)
        return self.classifier(pooled)


source = Text(str(Path(__file__).with_name("tokenizer.json")))
plan = ifed.build_train(
    net=TextNet(source.tok.vocab_size(), source.tok.pad_id()),
    source=source, target="label", loss=ifed.Loss.cross_entropy,
)
rows = Reviews.from_rows([
    {"text": "a great movie", "label": 1},
    {"text": "a terrible movie", "label": 0},
])
with ifed.submit(plan, ifed.LocalDatastore(datasets=[rows])) as task:
    state = task.result()
print(state.metrics.overall("loss"))
```

This is an execution check with two examples, not a useful sentiment model. Use your own labeled data and evaluation before interpreting the loss.

## Match the network inputs

Tokenization returns `[N, max_len]` int64 tensors. Short sequences are padded; long ones are truncated while preserving enabled special tokens. Padding and truncation follow the configured directions (right by default), with `max_len` setting the exact output width. The mask is 1 for real tokens and 0 for padding. Special tokens follow the tokenizer's post-processor unless `add_special_tokens=False` is passed to `tokenize`.

The source's output keys must match `net.forward` argument names. Tokenizer state is fixed; the embedding belongs to the trainable network. See the [tokenizer and column reference](reference/columns.md#tokenizer) for vocabulary and string operations.

## Use an existing text model

The [text/session example](../../../examples/pytorch-text-session/README.md) shows a traced Transformers model, multi-input binding and attachment. Build/load such a model locally before passing it to IFED. A trace records the executed path, so verify that it represents the shapes and control flow you intend to use.
