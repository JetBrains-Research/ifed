# PyTorch agent contract

The agent runs at data-owner edges and cannot be force-updated. The server,
executor, compiler and tool are ours to redeploy. This directory holds the
authored contract between them, so those can evolve without breaking agents
already in the field.

## The rule

- Servers/executor/compiler are always **>= released agents**, so two sides are
  compatible **iff they share the same `VERSION` MAJOR**.
- The obligation has a direction. **FORWARD** for what the agent *reads*
  (compiler/executor -> agent): a new writer must not break an old reader.
  **BACKWARD** for what the agent *writes* (agent -> server): the server must keep
  reading old agents.
- `VERSION` is `MAJOR.MINOR`, no patch. A compatible, additive change is a MINOR.
  A breaking change is a MAJOR and needs a coordinated fleet upgrade.
- **A change of meaning with no change of shape is a MAJOR by definition.**
  Renumbering the EvalStage bits, or redefining what `dataset_frac` means, keeps
  every signature and every hash identical. No check here can catch that; it is
  the author's duty.

## Authored files

| File | What it is |
|---|---|
| `VERSION` | the aggregate agent-facing contract version |
| `config.schema.json` | JSON Schema 2020-12 for the federate `config.json`. Closed core (`additionalProperties:false`, `if/then` conditional-required on `flow.kind` and `optimizer.type`) plus one free-additive `ext` object |
| `custom_classes.json` | the `torch.classes.ifed.*` TorchScript ABI, as the raw schema strings torch itself prints |
| `versions.json` | determinants that are not a schema: the `torch` pin, and the agent-state envelope's magic + major |
| `conformance/` | config documents plus `manifest.json` giving each an expected `accept` or `reject` |

`pins.json` is **generated**, not authored. It holds the SHA-256 of each authored
file above, so editing one without re-baselining fails a test.

## Generated files — do not edit

`config.schema.json` + `VERSION` + `versions.json` generate:

- Kotlin `ContractVersion.MAJOR` and `ContractEnums.DTYPES` (build dir)
- C++ `engine/pytorch/agent/generated/config_enums.h` (committed)
- Python `engine/pytorch/python/sdk/src/ifed/_contract.py` (committed)

**Generate, do not parse.** Anything derived from here is generated at build time,
so the sides cannot drift. `custom_classes.json` is the one exception: torch
*infers* each method's schema from the C++ method pointer
(`torch::class_<T>::def`), so the registration cannot be generated from a
manifest. That surface is guarded instead — a test compares the manifest against
the live registry.

## Commands

```bash
# check the contract; the build-time guards are ordinary tests
./gradlew test
make -C engine/pytorch/python build-native sync test   # adds the native ABI guard

# re-baseline after an intentional change
./gradlew :engine:pytorch:common:updateContract        # regenerate sources + re-pin pins.json
make -C engine/pytorch/python update-abi               # re-pin custom_classes.json from the live registry
```

Then decide whether the change was a MINOR or a MAJOR and edit `VERSION`.

## What is checked, and when

At build time:

- `pins.json` matches each authored file — catches an edit with no re-baseline.
- the committed C++ and Python generated files match the schema — catches a
  hand-edit or a skipped regeneration.
- the registered `torch.classes.ifed.*` ABI equals `custom_classes.json`. This
  needs the native bridge; `IFED_REQUIRE_NATIVE_GUARDS=1` makes a missing bridge
  fail instead of skip.
- the `conformance/` corpus gets the same verdict from networknt (Kotlin) and from
  jsonschema (Python) — catches the two validators disagreeing on the same bytes.
- every config the compiler emits validates against the schema and stamps
  `contract_major`.
- the `torch` pin reaches both the agent's libtorch and the server catalog.

At runtime:

- `PytorchAgentPlanBundle.validate()` schema-validates `config.json` and rejects a
  `contract_major` that is not the agent's. `additionalProperties:false` is what
  makes an added core key fail on an older agent.
- the C++ reader re-checks `contract_major` and reads every key with `at()`, which
  throws on absence. It parses with `ordered_json` because dataset keys bind
  positionally to `source()` in declaration order.
- the server rejects an agent-state envelope whose major is newer than it knows,
  before unpickling.
- the training loop checks `source()`'s arity against `config.datasets`.

## Scope

This covers the released-agent contract only. Out of scope, on other axes:
agent-internal build integrity, the server-internal metrics path (its producer and
its consumer are both ours and ship together), executor<->tool, the SDK against a
user's `plan.py`, and data-owner dataset inputs.

Known gaps, all of which fail loud rather than silently: the payload layout
*inside* the state blob is not pinned, `model.pt` is checked for existence and not
contents, `loss()` and parameter *order* in `source()` are not checked, and `ext`
is a silent-break channel by convention only. The agent also never tells the
server its contract major, so skew surfaces agent-side as `INVALID_CONFIG` instead
of being attributed.
