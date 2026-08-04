"""
Functional SDK — DESIGN PREVIEW. Nothing here runs yet.
=======================================================
The same computation as `../pytorch-text-classification`, written against the
proposed `ifed.FunctionalModel` / `ifed.Plan` / `ifed.TaskScope` API, and pushed
as far as the design goes: a native tokenizer baked into the artifact, a built-in
metrics accumulator, and a client loop that acts on what comes back.

None of `ifed.FunctionalModel`, `ifed.Plan`, `ifed.LocalTaskScope` or
`ifed.FederatedTaskScope` exist. This file is here to be *read*, so the shape can
be judged before any of it is built. See ../../docs/dev/functional-sdk-design.md.

One thing below is NOT in the design and is marked PROPOSED: `model.init_state()`.
The `evaluate=` hook started out that way too and has since been accepted as D12.
README.md records a second gap that cannot be shown in code, being an absence.

Everything is constructed inside `train`; module scope holds only declarations.
"""

import sys
from typing import Dict, List, Tuple

import torch
import torch.nn as nn

import ifed

# Temporary: delete this block once the functional API lands. Everything below is
# wired for real, so the only thing standing between this file and a working run
# is the missing API — which is exactly what makes it worth reading now.
_MISSING = [
    name
    for name in ("FunctionalModel", "Plan", "TaskScope", "LocalTaskScope", "FederatedTaskScope")
    if not hasattr(ifed, name)
]
if _MISSING:
    print(f"design preview: ifed has no {', '.join(_MISSING)}", file=sys.stderr)
    raise SystemExit(20)  # 20 = "cannot run here", the convention run.sh uses

# --- 1. The schema. The only class the API asks you to write (design D3). ------
# A String field means `data.tensors()` cannot be used (design §3.2): string
# columns are not tensors, so this schema forces an explicit `source`.


class Reviews(ifed.Dataset):
    text = ifed.String()
    label = ifed.Integer()


# --- 2. The module. -----------------------------------------------------------
# The tokenizer must be a `self.<attr>` on the module: that is what makes the
# `torch.classes.ifed.Tokenizer` custom-class swap fire, which bakes
# tokenizer.json into model.pt via def_pickle (design §5.3). No Python runs at
# training time, so the vocabulary has to travel inside the artifact.


class Net(nn.Module):
    def __init__(self) -> None:
        super().__init__()
        self.tok = ifed.Tokenizer.from_file("tokenizer.json", max_len=32)
        self.emb = nn.Embedding(self.tok.vocab_size(), 16, padding_idx=self.tok.pad_id())
        self.fc = nn.Linear(16, 2)

    def forward(self, input_ids: torch.Tensor, attention_mask: torch.Tensor) -> torch.Tensor:
        mask = attention_mask.unsqueeze(-1).float()
        emb = self.emb(input_ids) * mask
        pooled = emb.sum(dim=1) / mask.sum(dim=1).clamp_min(1.0)
        return self.fc(pooled)


# --- 3. The three agent-side functions. Plain functions, no class. -------------
# `module` reaches the tokenizer as `module.tok` — the supported route (§5.3).


def source(module: Net, data: Reviews) -> Dict[str, torch.Tensor]:
    input_ids, attention_mask = data.text.tokenize(module.tok)
    return {
        "input_ids": input_ids,
        "attention_mask": attention_mask,
        "label": data.label.tensor(),
    }


def forward(module: Net, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return module.forward(data["input_ids"], data["attention_mask"])


def loss(output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return nn.functional.cross_entropy(output, data["label"].long())


# Optional. Supplying `evaluate=` replaces the generated body, which otherwise just
# calls `metrics.update(...)`; the accumulator is handed in so anything extra can be
# tracked alongside it.
def evaluate(
    module: Net,
    output: torch.Tensor,
    data: Dict[str, torch.Tensor],
    metrics: ifed.Metrics,
    ctx: ifed.EvalContext,
) -> None:
    metrics.update(output, data["label"].long(), ctx)
    # Nothing can be collected from forward/loss themselves: track_* needs an
    # EvalContext to key the metric by stage, and only evaluate is given one. So a
    # loss metric is RECOMPUTED here, over the eval fraction rather than the
    # training batches. Free functions make that cheap — the class form has to
    # duplicate the loss expression (see the BinaryMetrics docstring in
    # sdk/src/ifed/metrics.pyi), whereas here `loss` is just callable again.
    metrics.track_avg("loss", float(loss(output, data)), ctx)
    confidence: List[float] = output.softmax(dim=-1).max(dim=-1).values.tolist()
    metrics.track_histogram("confidence", confidence, ctx)
    metrics.track_avg("tokens_per_row", float(data["attention_mask"].sum(dim=1).float().mean()), ctx)


# --- 4. Server callbacks. Every one is defaulted, so this block is optional. ---
# They take and return the plain state dict (D7) and are spliced into the
# generated plan to run server-side (§3.3), even though they live in this file.
# `weights` are sample counts derived from the metrics the agents reported, so
# this is a sample-weighted average without the caller wiring up n_sum.


def aggregate(
    contributions: List[Tuple[float, Dict[str, torch.Tensor]]],
) -> Dict[str, torch.Tensor]:
    # One list of (weight, state) pairs rather than two parallel lists: a weight
    # cannot drift away from the contribution it belongs to. `weighted_fedavg`
    # indexes weights[i] against param_dicts[i] with no length check, so the
    # parallel form mis-weights silently when they diverge.
    return ifed.weighted_fedavg(contributions)  # the default, spelled out


def finalize(
    state: Dict[str, torch.Tensor],   # previous global state
    update: Dict[str, torch.Tensor],  # the reduced agent contribution
    round: int,
) -> Dict[str, torch.Tensor]:
    # Returns the averaged GRADIENTS unchanged. The descent step deliberately does
    # not happen here — it happens in the client loop below, which is the whole
    # reason for driving iterations by hand. Doing it server-side instead would be
    #     return {k: v - 0.05 * update[k] for k, v in state.items()}
    # and would bake the learning rate into the compiled plan.
    return update


# --- 5. Pick a scope. ---------------------------------------------------------
# The two scopes implement one protocol, so choosing between them is the only
# environment-dependent line in the file (design §6.1). `./run.sh <env>` passes
# the environment straight through, so the same loop below runs unmodified in
# every one of them.

REVIEWS = [
    ("this movie was great and i loved it", 1),
    ("an absolute masterpiece of cinema", 1),
    ("wonderful acting and a brilliant story", 1),
    ("a delightful and heartwarming experience", 1),
    ("a terrible boring waste of time", 0),
    ("i hated every minute of this film", 0),
    ("dull predictable and poorly written", 0),
    ("the worst movie i have ever seen", 0),
]

# Shorthands, not a whitelist: any URL is a valid target, so `main.py
# https://ifed.internal` works too. The URLs are written out because `stgn`/`prod`
# are aliases the CLI resolves (ServerAliases.kt:33-36), which a Python client has
# no reason to inherit. `simulation` is absent because it is not an endpoint at all
# but a mode that spawns a local stack (ServerAliases.kt:43) — nothing to point at.
SERVERS = {
    "docker": "http://localhost:15080",
    "stgn": "https://stgn.ifed.jbf.app",
    "prod": "https://ifed.jbf.app",
}


def make_scope(target: str):
    if target == "play":
        # In-process, no infrastructure: the client supplies the data that deployed
        # agents would otherwise hold — one dict per simulated agent. Cardinality is
        # therefore len(datasets), and cannot be stated separately (D18): asking for a
        # different number of agents than datasets supplied is a contradiction.
        rows = [{"text": text, "label": torch.tensor(y)} for text, y in REVIEWS]
        return ifed.LocalTaskScope(datasets=[{"Reviews": rows}, {"Reviews": rows}])
    # Anything else is a server: a shorthand above, or a URL passed through as-is.
    # No `datasets=`: which datasets the task needs is inferred from the Dataset
    # annotations on `source` (D2/D15), the same way the CLI derives the policy when
    # task.yaml omits its `datasets:` block. Only a non-default availability policy —
    # min_count, slice, version — would need stating, and this task wants none.
    # The scope is the cohort (D18/D19): who runs the task, and how many. `new_task`
    # below is then purely what to compute. None of this applies to LocalTaskScope,
    # which has no real agents to select.
    return ifed.FederatedTaskScope(
        server=SERVERS.get(target, target),
        population="/hive",                     # default "/"
        version="1.*",                          # default None = any agent version
        cardinality=2,                          # default 2 agents per iteration
        assign_separation=1,                    # default 0 = an agent may be reassigned at once
        requires=ifed.Requirements(             # default None = no constraints (D14)
            gpu=False,                          # default None = either
            memory_mb=512,                      # default None = any
        ),
    )


# --- 6. Drive the iterations. -------------------------------------------------


# Takes a scope rather than opening one: the two scopes implement a single
# protocol (design §6.1), so nothing in here knows or cares which it was handed.
def train(scope: ifed.TaskScope) -> None:
    model = ifed.FunctionalModel(
        module=Net(),
        source=source,
        forward=forward,
        loss=loss,
        # Replaces the class form's hand-rolled acc_sum/n buffers, their zeroing in
        # load() and their packing in dump(). Per-class tp/fp/fn come for free, and
        # the generator emits the matching multiclass_metrics() derivation server-side.
        metrics=ifed.MulticlassMetrics(num_classes=2),
        evaluate=evaluate,
    )
    plan = ifed.Plan(model=model, aggregate=aggregate, finalize=finalize)
    task = scope.new_task(
        plan=plan,                              # required
        batch_size=8,                           # default None = whole dataset in one batch
        # Training settings, flat — no Flow.Train wrapper (D16). The generator
        # reassembles them into Flow.Train in the plan it emits, so the mapping has
        # to stay total (§5.4).
        optimizer=None,                         # default None = FedSGD: raw gradients, no
                                                #   local optimizer step (sdk/__init__.py:44-47)
        local_epochs=1,                         # default 1; must stay 1 when optimizer is None,
                                                #   config.py:195 rejects anything else
        shuffle=True,                           # default True
        eval_stage=(                            # default AFTER_TRAIN; a bitmask, 1..7,
            ifed.EvalStage.BEFORE_TRAIN         #   so stages compose with `|`. Evaluating
            | ifed.EvalStage.AFTER_TRAIN        #   at both ends measures the round itself.
        ),
        eval_frac=0.2,                          # default 0 = train only (D13). Setting it is how
                                                #   evaluation is asked for, and doing so without a
                                                #   metrics=/evaluate= on the model is a generation
                                                #   error. Also picks the flow (D17): 0 train-only,
                                                #   1 evaluate-only, between = train then evaluate
        # Nothing about the cohort here: population/version/cardinality/
        # assign_separation/requires all live on the scope (D19). Of the rest of
        # task.yaml, `iterations` is gone (the loop below replaces it), `init` is gone
        # (model.init_state()), and `datasets` is inferred from `source` (D15).
    )

    # The client owns the weights, so it owns the optimizer. None of this is in the
    # compiled artifact: the learning-rate schedule and the momentum buffer live
    # here, and can change between rounds without recompiling.
    # PROPOSED, not in the design: `model.init_state()`. Under FedSGD what comes
    # back is gradients, so the client never receives weights and must hold them
    # from the start; seeding with None cannot work here. It comes off the model
    # because that is where the value already is — the model holds the module, so
    # its parameters exist at declaration time, pretrained ones included (§5.2).
    weights = model.init_state()
    velocity: Dict[str, torch.Tensor] = {}

    for step in range(20):
        # Pass the weights back in. Under FedSGD what comes out is gradients, not
        # weights — the return TYPE never changes with config, only its meaning
        # does (§4.3). This is the case that genuinely names a state: the client
        # produced it, so the SDK uploads it as the next sourceState.
        grads, metrics = task.iterate_next(weights)

        lr = 0.05 * (0.95 ** step)              # decay, decided per round
        for name, g in grads.items():
            velocity[name] = 0.9 * velocity.get(name, torch.zeros_like(g)) + g
            weights[name] = weights[name] - lr * velocity[name]

        # Metrics reach the client rather than a server-side hook — there is no
        # per-iteration metrics channel on the wire, so they ride inside the state
        # struct (§7, D5/D8). Stopping is therefore the client's call too.
        # Keys carry the stage they were measured at — `_stage_prefix` prepends
        # `before_train_` / `after_epoch_{i}_` / `after_train_` (metrics.py:27-36),
        # so composing two stages above is what makes this delta readable at all.
        # There is no bare `accuracy` key.
        print(
            f"round {task.round}: lr={lr:.4f} "
            f"loss={metrics['after_train_loss']:.4f} "
            f"accuracy {metrics['before_train_accuracy']:.3f}"
            f" -> {metrics['after_train_accuracy']:.3f} "
            f"f1={metrics['after_train_f1_0']:.3f}/{metrics['after_train_f1_1']:.3f} "
            f"tokens/row={metrics['after_train_tokens_per_row']:.1f}"
        )
        if metrics["after_train_accuracy"] > 0.95:
            break

    # The contrast: with a local optimizer (optimizer=ifed.Optimizer.Sgd(...)) the
    # agents return weights and the server already holds the result, so the loop body
    # is just
    #
    #     state, metrics = task.iterate_next()
    #
    # with no argument and no state on the wire at all.


if __name__ == "__main__":
    # The scope is a context manager because leaving it stops the tasks it created
    # (design D10), so its lifetime is the program's, not one training run's.
    with make_scope(sys.argv[1] if len(sys.argv) > 1 else "play") as scope:
        train(scope)
