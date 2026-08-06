"""
Text Classification — Federated PyTorch Plan
=============================================
Tokenizes raw text natively (HF tokenizer.json baked into model.pt) and trains a
mean-pooled embedding classifier. Demonstrates ifed.Tokenizer + StringColumn.tokenize.
"""

import torch
import torch.nn as nn
from pathlib import Path
from typing import Dict, NamedTuple, Optional

import ifed
from ifed import Dataset, String, Integer, FederatedModel, Flow, Optimizer, load_params, dump_params


class AgentState(NamedTuple):
  params: Optional[Dict[str, torch.Tensor]]
  metrics: Dict[str, float]


class AggrState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: Dict[str, float]


class ServerState(NamedTuple):
  model_params: Optional[Dict[str, torch.Tensor]]
  round: int


class InterState(NamedTuple):
  round: int


class Reviews(Dataset):
  text = String()
  label = Integer()


class TextClassifier(FederatedModel):
  def __init__(self):
    super().__init__(
      flow=Flow.Train(
        optimizer=Optimizer.Sgd(lr=0.05, momentum=0.9),
        local_epochs=1,
      ),
      batch_size=8,
    )
    self.tok = ifed.Tokenizer.from_file("tokenizer.json", max_len=32)
    self.emb = nn.Embedding(self.tok.vocab_size(), 16, padding_idx=self.tok.pad_id())
    self.fc = nn.Linear(16, 2)

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    m: Dict[str, float] = {}
    return AgentState(params=dump_params(self), metrics=m)

  def source(self, data: Reviews) -> Dict[str, torch.Tensor]:
    input_ids, attention_mask = data.text.tokenize(self.tok)
    return {
      "input_ids": input_ids,
      "attention_mask": attention_mask,
      "label": data.label.tensor(),
    }

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    mask = data['attention_mask'].unsqueeze(-1).float()
    emb = self.emb(data['input_ids']) * mask
    pooled = emb.sum(dim=1) / mask.sum(dim=1).clamp_min(1.0)
    return self.fc(pooled)

  # noinspection PyMethodMayBeStatic
  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data['label'].long())


def init(dir: Optional[Path]) -> ServerState:
  return ServerState(model_params=None, round=0)


def prepare(server_state: ServerState):
  return (
    AgentState(params=server_state.model_params, metrics={}),
    InterState(round=server_state.round),
  )


def aggregate(agent_states: list[AgentState]) -> AggrState:
  return AggrState(
    params={
      key: torch.stack([s.params[key] for s in agent_states]).mean(dim=0)
      for key in agent_states[0].params
    },
    metrics={},
  )


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(
    model_params=aggr_state.params,
    round=inter_state.round + 1,
  )


if __name__ == "__main__":
  from ifed_player import play

  def make_reviews():
    samples = [
      ("this movie was great and i loved it", 1),
      ("an absolute masterpiece of cinema", 1),
      ("a terrible boring waste of time", 0),
      ("i hated every minute of this film", 0),
    ]
    return [{"text": t, "label": torch.tensor(y)} for t, y in samples]

  play(__file__, datasets=[
    {"Reviews": make_reviews()},
    {"Reviews": make_reviews()},
  ])
