import argparse
import sys
import warnings
from pathlib import Path
from typing import Dict

import torch
from transformers import BertConfig, BertForSequenceClassification
from transformers.utils import logging as hf_logging

import ifed
from ifed import Dataset, FedAvg, Integer, Metrics, Optimizer, Output, Scores, String, Target
from ifed.agent import detect_device

hf_logging.set_verbosity_error()  # HF warns about its own unset loss_type; loss() below is used

MAX_LEN = 16
ITERATIONS = 2

class Reviews(Dataset):
  text = String()
  note = String()
  label = Integer()

class Text(ifed.Source):

  def __init__(self, path: str, max_len: int):
    super().__init__()
    self.tok = ifed.Tokenizer.from_file(path, max_len)

  def forward(self, data: Reviews) -> Dict[str, torch.Tensor]:
    input_ids, attention_mask = data.text.tokenize(self.tok)
    return {
      "input_ids": input_ids,
      "attention_mask": attention_mask,
      "label": data.label.tensor(),
    }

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
  labelled = [{"text": text, "note": "not tokenized", "label": 1} for text in POSITIVE]
  labelled += [{"text": text, "note": "not tokenized", "label": 0} for text in NEGATIVE]
  return labelled

def loss(output: Output, target: Target) -> torch.Tensor:
  return torch.nn.functional.cross_entropy(output, target.long())

def evaluate(output: Output, target: Target) -> Scores:
  hits = float((output.argmax(dim=1) == target.long()).sum().item())
  return {"acc": hits / float(target.size(0)), "hits": hits}

def encoder(vocab: int, pad: int, device: str) -> torch.jit.ScriptModule:
  cfg = BertConfig(
    vocab_size=vocab, hidden_size=32, num_hidden_layers=2, num_attention_heads=2,
    intermediate_size=64, max_position_embeddings=MAX_LEN, pad_token_id=pad, num_labels=2,
  )
  cfg.return_dict = False  # element 0 of a tuple is read as the prediction; a dict is refused
  torch.manual_seed(42)
  bert = BertForSequenceClassification(cfg).eval()
  # Share one query projection across both transformer layers.
  bert.bert.encoder.layer[1].attention.self.query.weight = bert.bert.encoder.layer[0].attention.self.query.weight
  bert.to(device)
  example = (
    torch.zeros(2, MAX_LEN, dtype=torch.long, device=device),
    torch.ones(2, MAX_LEN, dtype=torch.long, device=device),
  )
  with warnings.catch_warnings():
    warnings.simplefilter("ignore", torch.jit.TracerWarning)
    traced = torch.jit.trace(bert, example)
  return traced.cpu()  # the weights travel as CPU tensors; the baked constants keep `device`

def build(device: str) -> ifed.Plan:
  src = Text(str(Path(__file__).with_name("tokenizer.json")), MAX_LEN)
  return ifed.build_train(
    net=encoder(src.tok.vocab_size(), src.tok.pad_id(), device),
    source=src,
    target="label",
    loss=loss,
    evaluate=ifed.Evaluate(evaluate, holdout=0.5),
    metrics=Metrics().register(avg=["acc"], sum=["hits"]),
    batch_size=4,
    strategy=FedAvg(optimizer=Optimizer.Adam(lr=0.002), local_epochs=4),
  )

def datastore(options):
  if options.server is None:
    reviews = Reviews.from_rows(rows())
    return ifed.LocalDatastore(datasets=[reviews] * options.cardinality)
  return ifed.FederatedDatastore(**(options | {"gpu": False if options.gpu is None else options.gpu}))

def main(argv: list) -> int:
  parser = argparse.ArgumentParser(description="Text training with resumable sessions")
  parser.set_defaults(population="/hive", iterations=ITERATIONS)
  return ifed.cli.run(execute, parser=parser, argv=argv[1:])


def execute(args):
  if args.ifed.datastore.gpu is True:
    raise ValueError("this example traces remote models on CPU; use --no-gpu")
  store = datastore(args.ifed.datastore)
  device = args.ifed.session.device
  if device == "auto":
    device = detect_device() if isinstance(store, ifed.LocalDatastore) else "cpu"
  print(f"tracing on {device}")
  with ifed.session(build(device), store, **args.ifed.session) as run:
    print(f"task: {run.task_id}")
    state = run.result()
    while state.round < args.ifed.submit.iterations:
      state = run.step().result()
      acc = state.metrics.after_train("acc")
      print(f"iteration {run.iteration}: round={state.round}, acc={acc:.3f}")

  print("hits:", state.metrics.after_train("hits"))
  names = list(state.params or {})
  print(f"params: {len(names)} tensors, first three {names[:3]}")
  return 0

if __name__ == "__main__":
  raise SystemExit(main(sys.argv))
