"""An off-the-shelf HF encoder, stepped one iteration at a time: `ifed.Tokenizer` + `ifed.session`.

Run it as `uv run python reviews.py [target]`, where target is "local" (step here on the rows
below), "prod", "stgn" or a base URL (open a client-driven task on that driver).

The loop stops when the held-out accuracy clears TARGET_ACC, which is a rule a fixed
iteration count cannot express.
"""

import os
import sys
import warnings
from pathlib import Path

import torch
from transformers import BertConfig, BertForSequenceClassification
from transformers.utils import logging as hf_logging

import ifed
from ifed import Dataset, FedAvg, Integer, Metrics, Optimizer, Output, Scores, String, Target
from ifed.agent import detect_device

hf_logging.set_verbosity_error()  # HF warns about its own unset loss_type; loss() below is used

MAX_LEN = 16
TARGET_ACC = 0.90
MAX_ITERATIONS = 12


class Reviews(Dataset):
  text = String()
  note = String()
  label = Integer()


POSITIVE = [
  "this movie was great and i loved it",
  "an absolute masterpiece of cinema",
  "wonderful acting and a brilliant story",
  "a delightful and heartwarming experience",
  "i loved every minute of this film",
  "brilliant acting and a wonderful story",
  "a great film and a delightful story",
  "the movie was wonderful and heartwarming",
]

NEGATIVE = [
  "a terrible boring waste of time",
  "i hated every minute of this film",
  "dull predictable and poorly written",
  "the worst movie i have ever seen",
  "a boring and dull experience",
  "the acting was terrible and poorly written",
  "this film was a waste of time",
  "the worst story i have ever seen",
]


def rows() -> list:
  """One agent's data, one dict per record. Every sentence uses only tokenizer.json's 44 tokens.

  datastore.yaml holds these same rows for the simulated agents, which cannot import a script.
  """
  # 'note' is a second String() field, and features_emb= is what keeps it out of the tokenizer
  labelled = [{"text": text, "note": "not tokenized", "label": 1} for text in POSITIVE]
  labelled += [{"text": text, "note": "not tokenized", "label": 0} for text in NEGATIVE]
  return labelled


def loss(output: Output, target: Target) -> torch.Tensor:
  return torch.nn.functional.cross_entropy(output, target.long())


def evaluate(output: Output, target: Target) -> Scores:
  """Measured on the held-out rows, and it is what the loop below decides on."""
  hits = float((output.argmax(dim=1) == target.long()).sum().item())
  return {"acc": hits / float(target.size(0)), "hits": hits}


def encoder(vocab: int, pad: int, device: str) -> torch.jit.ScriptModule:
  """A stock BertForSequenceClassification, handed over traced: script cannot read HF code."""
  cfg = BertConfig(
    vocab_size=vocab, hidden_size=32, num_hidden_layers=2, num_attention_heads=2,
    intermediate_size=64, max_position_embeddings=MAX_LEN, pad_token_id=pad, num_labels=2,
  )
  cfg.return_dict = False  # element 0 of a tuple is read as the prediction; a dict is refused
  bert = BertForSequenceClassification(cfg).train().to(device)
  example = (
    torch.zeros(2, MAX_LEN, dtype=torch.long, device=device),
    torch.ones(2, MAX_LEN, dtype=torch.long, device=device),
  )
  with warnings.catch_warnings():
    # the trace bakes the branches it took, and [N, MAX_LEN] int64 is the only shape it ever sees
    warnings.simplefilter("ignore", torch.jit.TracerWarning)
    # check_trace= off because dropout is on: two runs of the same input differ by design
    traced = torch.jit.trace(bert, example, check_trace=False)
  return traced.cpu()  # the weights travel as CPU tensors; the baked constants keep `device`


def build(device: str) -> ifed.Plan:
  # the tokenizer is loaded here because sizing the embedding needs its vocab and pad id,
  # and passing it to build_train is what bakes tokenizer.json into model.pt
  tok = ifed.Tokenizer.from_file(str(Path(__file__).with_name("tokenizer.json")), max_len=MAX_LEN)
  return ifed.build_train(
    net=encoder(tok.vocab_size(), tok.pad_id(), device),
    source=Reviews,
    tokenizer=tok,
    # without this every String() field is tokenized, and 'input_ids' would match two columns
    features_emb=["text"],
    target="label",
    loss=loss,
    evaluate=ifed.Evaluate(evaluate, holdout=0.5),
    metrics=Metrics().register_avg("acc").register_sum("hits"),
    # 16 rows an agent: small batches over four local epochs are what make one iteration move
    batch_size=4,
    strategy=FedAvg(optimizer=Optimizer.Adam(lr=0.002), local_epochs=4),
  )


def datastore(target: str):
  """Where the data is: "local" is the rows above, anything else is a server's agents."""
  if target == "local":
    # BuiltInDataset holds the rows themselves, so a local run reads no file at all.
    reviews = ifed.BuiltInDataset("Reviews", rows())
    return ifed.LocalDatastore(datasets=[reviews, reviews])
  # gpu=False so every agent trains on the CPU, the device main() traces on for a server.
  return ifed.FederatedDatastore(server=target, population="/hive", cardinality=2, gpu=False)


def main(argv: list) -> int:
  target = argv[1] if len(argv) > 1 else os.environ.get("IFED_SERVER", "prod")
  store = datastore(target)
  # a trace bakes the device it ran on into its constants, so trace where the training will run
  device = detect_device() if isinstance(store, ifed.LocalDatastore) else "cpu"
  print(f"tracing on {device}")

  # No iteration count: the loop below is the schedule, and close() ends the task.
  with ifed.session(build(device), store) as run:
    state = None
    for _ in range(MAX_ITERATIONS):
      state = run.step(state)
      acc = state.metrics.after_train("acc")
      print(f"iteration {run.iteration}: round={state.round}, acc={acc:.3f}")
      if acc >= TARGET_ACC:
        print(f"done: held-out accuracy reached {TARGET_ACC:.0%}")
        break
    else:
      print(f"stopped at the {MAX_ITERATIONS}-iteration cap")

  print("hits:", state.metrics.after_train("hits"))
  names = list(state.params or {})
  print(f"params: {len(names)} tensors, first three {names[:3]}")
  return 0


if __name__ == "__main__":
  raise SystemExit(main(sys.argv))
