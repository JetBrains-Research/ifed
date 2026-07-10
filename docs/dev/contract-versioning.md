# Agent↔Server Contract Versioning

> Application of [`versioning.md`](versioning.md) — the **window + gate** specialization of those base principles for the `wire` / `convention` / execution facets.

The executor's SDK evolves while agents run older baked SDKs. Each engine gets a **contract version**; both directions of the wire are gated so an incompatible agent is never assigned a task.

- **A→S (result):** the server reads the state an agent produced. Gated on the agent's produced version fitting the server's readable range.
- **S→A (execution):** the agent runs the tool-compiled `model.pt`/`config.json` against its own baked ops/classes/reader (`torch::jit::load`, `training_loop.cpp:332`). Gated on a stamp the tool writes into the artifact fitting the agent's executable window.

Three independent contracts — **transport** (shared envelope), **pytorch**, **kotlin** — each fingerprinted from tagged structural signatures, classified additive/breaking by rule, and reduced to a `[min..max]` window per build. Gating hangs off the existing `CapabilityMatcher.matches()` choke point (`CapabilityMatcher.kt:39`, called from `AssignmentPoller.poll()` and reused by `FleetAggregator`).

---

## 1. Contract inventory

Direction: **A→S** = agent produces / server reads; **S→A** = tool produces / agent executes. Signature = all fields with required/optional. Checker = the wire-projection probe (§2); where a cell says "→ hash", the golden hashes the *normalized signature*, not raw serialized bytes (§2).

### 1a. Transport (engine-independent)

| Part | Dir | Signature | Checker | Risk |
|---|---|---|---|---|
| **AgentSubmission** | A→S | `agentId`, `iterationId`, `checksum:hex-64` — required | serialize fixture → hash; assert checksum 64-hex, no extra keys | JSON name-keyed (reorder safe); same-index rename swaps values |
| **ArtifactReference / Group** | A→S | `path`, `checksum:empty\|hex` / `dir`, `refs:List` | serialize both → hash; assert `ungroup()` prepends `dir` | checksum mismatch loud (`Checksum.kt:18-42`); empty checksum skips verify |
| **IFEDMagicStateHeader** | A→S | `magic[4]=IFED`, `version:u32 LE`, payload | assert first bytes `IFED`+version; reload payload | wrong magic → ZIP parse (size-capped); bad version → loud |
| **ConfigJsonPlumbing** | S→A | `model_class`, `datasets:Map` (flow/optimizer opaque) | hash `config.json` bytes; assert `model_class`+`datasets` present | key rename silently breaks materialization; gated by stamp |
| **AggregationArgs** | S↔S | `taskId`, `iterationNumber:Long`, `plan`, `agentStates`, `aggrState`, `engine`, `storage` — required | serialize → hash; assert all present, storage tag present | driver→executor, **not agent-facing** — a service-to-service contract (coordinated deploy per [`versioning.md`](versioning.md) §9, not agent-gated); `refs`/`dir` drift corrupts paths |
| **AgentTaskRequest** | A→S | `population`, `version`, `runtimeVersion`, `capabilities{…,kotlinContract,pytorchContract}`, `capacity`, `datasets` | serialize → hash; assert contract fields parseable when engine present | missing contract field ⇒ fail-closed vs a set requirement (§3d) |
| **ArtifactStamp** (frozen) | S→A | `{contract:{pytorch?, kotlin?}}` — tiny fixed-format sidecar, never evolves | emit for canonical compile; assert an *old* reader parses a *new* artifact's stamp | must stay parseable regardless of `config.json` drift; format is frozen |

### 1b. PyTorch

Execution surface (S→A) — what the agent's baked SDK must be able to run — is gated by the stamp; result surface (A→S) is gated by the range.

| Part | Dir | Signature | Checker | Risk |
|---|---|---|---|---|
| **Op registry `torch.ops.ifed.*`** | S→A | set of `(qualname, schema)` | enumerate → **sort by qualname** → hash; assert every op the plan emits resolves | missing/renamed op → `unknown builtin op` at load/forward; not caught by bridge hash |
| **Class registry `torch.classes.ifed.*`** | S→A | classes + method/`def_pickle` schemas (`Tokenizer` `torch_library.cpp:77-106`, `:82`) | enumerate → sort → hash; assert `def_pickle` round-trips baked blob | `def_pickle` format drift → unpicklable / silently mis-decoded |
| **config.json / FederateConfigJson** | S→A | `modelClass`, `datasets{fields{name,dtype,dims?}}` | hash JSON bytes; assert keys, field order, dtype enums | compiler key rename vs verbatim C++ reader; gated by stamp |
| **Tokenizer baked format** | S→A | `from_file`, `vocab_size`, `token_to_id`, `pad_id`, baked via `def_pickle` | load `tokenizer.json`, script+save+load; assert vocab, tokenize shape/mask | format change → old agent decodes wrong shape silently; gated by stamp |
| **MetricsBundle** | A→S | NamedTuple `scalars:Dict[str,float]`, `histograms:Dict[str,List[float]]` (`metrics.py:13-15`) | pickle canonical instance → hash; assert round-trip, suffix set unchanged | length-only bind → `scalars↔histograms` reorder swaps silently |
| **AgentState envelope** | A→S | 8-byte header + torch pickle of flattened NamedTuple | serialize fixture → hash; assert magic, header size, pickle loads | position bind (`phases.py:237`) → field reorder loads wrong slots |
| **`_reconstruct_state`** | A→S | bind by name via manifest (§4b) | nested fixture → reconstruct; assert type + field identity | today position-only (`phases.py:230,237`) — the core corruption site |
| **Aggregation-suffix semantics** | A→S | `(_avg,_sum,_min,_max)` → reduction; else ignored | 2-bundle aggregate → assert reductions, FedAvg weights | typo suffix silently drops metric; conflicting suffix loud |

Plan-derived (per-task, unversioned) = the concrete AgentState/ServerState shapes; they compose SDK-owned types and are protected by the tolerant reader.

### 1c. Kotlin

Field identity = **constructor position**, kotlinx-protobuf, no `@ProtoNumber`; `Serializer.kt:16` sets `encodeDefaults = true` (non-null defaults reach the wire).

| Part | Dir | Signature | Checker | Risk |
|---|---|---|---|---|
| **Serializer protocol** | both | descriptor from `primaryConstructor.parameters` in order; `(name, KSerializer, required)` | `proto.encodeToByteArray(createSerializer(type), fixture)` → hash; **include a non-null-default fixture** | reorder = silent swap (`Serializer.kt:53-93`); missing required / extra index / type change → loud |
| **FederateContext** | S→A | `@Serializable (plan,input,output,datasets,taskId,device?,datasetSlice)` (`AgentEngine.kt:6-15`) | serialize fixture → check presence/order; decode server-written state | state-format drift loud (`KotlinAgentEngine.kt:30`) |
| **Plan-derived state types** | both | `init/prepare/aggregate/finalize` return types; identity = ctor position | extract from plan JAR; serialize fixtures → hash | reorder silent; missing required loud; optional-default forward-compat only if default-ignored in aggregation |

---

## 2. Checker harness

**Location.** New leaf `:common:contract` (JVM: transport + kotlin probes, `SchemaSignature` diff, `ContractRange`, manifests) + `engine/pytorch/python/{sdk,server}/tests` (pytorch probes).

**Probe.** `WireProbe.project() → (wireHash, signature)`; never reads source text. Two kinds:
- **structural** — hash a **normalized signature** of the declared shape (field tags/names/types/required-ness in canonical order), **not** raw serialized bytes: serialized-byte hashes drift across Jackson/protobuf/pickle/libtorch versions and would flip the golden on a mere library upgrade. A canonical-fixture round-trip (serialize→deserialize→equal) is a supplementary conformance check; the golden hashes the *signature*. Catches shape/wire changes; blind to meaning.
- **behavioral** — assert the intended *convention* on a fixture (e.g. `_min` reduces to the minimum, the suffix→reduction rules, `_reconstruct_state` name-binding, tokenizer output). The golden hashes the checked-in *expected* values (the spec), **not** runtime output.

This decouples impl from contract: a server-implementation change (e.g. fixing an aggregation bug) that still satisfies the assertion is a normal conformance test — you fix the code, and the contract fingerprint never moves. It is **not** a contract event. Only **editing the asserted convention** flips the golden — a deliberate contract change, structurally invisible to `classify`, so it defaults to breaking (§3a). Coverage bounds this: a convention you never assert can't be protected, so the high-risk semantics need explicit assertions. The pytorch op/class probe enumerates the registry and hashes `(qualname, schema)` **sorted by qualname** (registration/load order must not affect the hash).

**Golden.** A checked-in `{part → wireHash}` map per contract plus an aggregate fingerprint (`sha256` of the sorted map).

**Drift check** — a plain `check`-wired JUnit test per JVM contract + `pytest` for pytorch, run locally with `./gradlew check` / `pytest` (no CI required; wire it into a git pre-push hook to block unblessed drift, and drop the same targets into CI later unchanged). Build the live map, diff against golden.
- any **changed** value → **fail** (unblessed wire drift; run regen + record a manifest entry).
- any **removed** key → **fail**.
- a **new** key → **fail by default**: a newly covered surface may already have drifted uncaught, so it must not silently become the baseline. Passes only with an explicit recorded baseline for that part.

**Regen.** `regenContractGolden` (Gradle) / `pytest --regen` rewrite the golden; never on the default path. Regen blesses the fingerprint but does **not** set the version: the accompanying manifest entry records what `classify` (§3a) returns — **breaking → major** (`min` jumps), **additive → minor** (`min` stays), **new-probe-only** with the covered surface unchanged → no version change. the drift check rejects a golden change whose manifest entry disagrees with `classify`. Golden + manifest land in one change.

---

## 3. Version model & gates

### 3a. Classification (structural-signature diff)

`classify(prev, curr) → ADDITIVE | BREAKING`, a pure function over the *structural* diff. It returns **additive** only when the diff proves it (e.g. an added optional, default-ignored field). A **behavioral**-probe flip with no structural delta cannot be proven compatible, so it **defaults to breaking** (fail-safe). Asymmetric override: escalating to breaking is always allowed; **downgrading to additive** — e.g. a server-internal fix that leaves old agents' inputs valid — needs an explicit justified `-Padditive` assertion, reviewed like a new-probe baseline. The drift check fails on any silent under-declaration.

| Change | Class |
|---|---|
| add optional field **that is default-ignored in aggregation** (server treats absent == not-contributed) | additive |
| add optional field the server **defaults into aggregation** | breaking (`encodeDefaults=true` puts the default on the wire → fabricated value) |
| add required / remove / change type / reorder / rename at same tag | breaking |
| add or change an **execution-surface** entry (new/renamed op schema, `def_pickle` change, config key rename) | breaking |
| add a new probe key | breaking by default (§2), downgradable with a recorded baseline |

### 3b. Window

The window is the semver number: `max` = current version, `min` = `MAJOR.0.0` (everything within a major is mutually compatible, so the floor is the major boundary — no separate history). A **lower `min` is declared explicitly only when back-compat shims widen the window** below the current major (the PyTorch dual-read, §4b). `VersionRange`/`Version` reuse `population.…` verbatim.

- **Agent** bakes and reports its **single contract version**; its window `[MAJOR.0.0 .. version]` is derived from it.
- **Server** carries its readable range in `Requirements` — `[MAJOR.0.0 .. current]`, lowered by a declared `min` only if it retains shims.
- **Tool/executor** stamps each artifact with the **single version** it compiled against.

Each gate (§3d) reduces to `same major && producer ≤ consumer`.

### 3c. Reported / carried fields

- `EngineCapabilities` (`Capability.kt:26-30`) gains `kotlinContract`, `pytorchContract` = the agent's single contract version (window `[MAJOR.0.0..version]` derived), read in `AgentFactory.create` (`:126-127`) from baked `{kotlin,pytorch}-contract-version.txt` (build task mirrors `generateAgentVersion` / `bridge-version.txt`).
- `Requirements` (`Capability.kt:58,62`) gains, per engine: `*ContractRange` (server readable range, A→S) and `*ContractStamp` (artifact point value, S→A).

### 3d. Gates

In `CapabilityMatcher.matches`, after the `engineVersion` line, per the task's engine:

- **A→S:** `serverReadableRange.contains(agentWindow.max)` — the server can read what the agent produces.
- **S→A:** `agentWindow.contains(artifactStamp)` — the agent can execute the artifact.
- **Fail-closed:** a null agent contract against a set requirement → reject.

The requirement is set **unconditionally** by the tool/executor whenever the task uses that engine — never left null, never conditioned on fleet state — so a legacy agent that reports no contract is excluded immediately. Opt out only via `require.<engine>-contract: '*'`. For a homogeneous fleet (agents and SDK share `max`) the gate is a no-op.

The **agent re-asserts** `agentWindow.contains(stamp)` at task pickup, fail-closed and loud, before the federate cycle — defense against misrouting/races.

`AssignmentPoller` already routes through `matches()`, and `FleetAggregator.localSnapshot` reuses it, so `ifed browse` inherits the gate. Add a `byContract` tally to `FleetBrowse` and a two-pass diagnostic distinguishing "N agents present but out of contract range" from "no agents".

### 3e. Stamp, determinism, rollback

- **Frozen stamp:** the `ArtifactStamp` (§1a) is a minimal fixed-format sidecar in the transport envelope, not inside the evolving config body, so an old agent always parses it and *then* decides whether to read the config.
- **Who stamps:** local runs — the tool, from its bundled manifest `max`; remote runs — the executor/catalog is authoritative (`GET /executor/v1/catalog` surfaces the range), and the aggregating executor must itself be in range.
- **Determinism:** the op/class surface is enumerated and hashed sorted by qualname; a shuffle-invariance property is asserted in CI.
- **Rollback:** if the server rolls back, its `max` drops; newer agents are correctly rejected for new work while in-flight (already stamped and pickup-checked) tasks complete.

---

## 4. Per-engine evolution

### 4a. Kotlin — `@ProtoNumber` pin + tolerant reader

Plan classes are un-annotatable, so inject the tag in the descriptor (`Serializer.kt:53-57`):

```kotlin
element(paramName, fieldSerializers[index].descriptor,
        annotations = listOf(ProtoNumber(index + 1)),
        isOptional = param.isOptional || param.type.isMarkedNullable)
```

kotlinx assigns `index+1` by default, so this is **byte-identical today** — the CI fixture family (including a **non-null-default** field, since `encodeDefaults=true` emits it) asserts identical bytes before/after. A frozen tag then stays glued to its field across reorders.

- **Tolerant reader:** delete the unknown-index throw (`:86-89`) — protobuf skips unknown tags; keep the required-missing throw (`:97-103`).
- **Tag discipline (harness-enforced):** append-only, never insert mid-list, never reuse a hole; type change at a tag is breaking.
- **Fingerprints:** the serializer protocol (fixed fixture family) + `FederateContext` (add source `@ProtoNumber` on every field).

### 4b. PyTorch — named envelope (result) + execution-surface fingerprint

**Result — header v2 + named manifest.** Repurpose the header version field to the contract version and add a length-prefixed JSON manifest before the (byte-identical) pickle:

```
0    : 'I','F','E','D'
4    : uint32 LE contract version
8    : uint32 LE manifest length M      (version>=2)
12   : manifest JSON, M bytes           (version>=2)
12+M : torch pickle payload
```

Manifest = the topological NamedTuple field-name set the server already computes (`state.py:_collect_user_named_tuples`), emitted by the compiler as `state_schema.json` (`compiler/__init__.py:57-59`), forwarded by the bridge (`training_loop.cpp:397-398`, `safetensors.cpp` write/read). `_reconstruct_state` (`phases.py:217-246`) binds by **name**: present → take, absent+default → default (tolerant), absent+no-default → hard-fail, extra → ignore.

**Migration — dual-read.** The server discriminates on the header version: `1` → legacy positional, `>=2` → name-bound. Old and new agents coexist; `min` stays, `max` advances. Drop the v1 branch only after the fleet's minimum `runtimeVersion` exceeds the tagged build.

**Execution — the pytorch contract version also fingerprints** `sha256` of sorted `(qualname, schema)` for `torch.ops.ifed.*` and `torch.classes.ifed.*` (incl. `Tokenizer.def_pickle`), the config.json schema, and the tokenizer format. Any change bumps the version → re-stamps new artifacts → the §3d gates exclude out-of-range agents before load-time failure.

---

## 5. Touch points

| File | Change |
|---|---|
| `common/types/.../Capability.kt:26-30` | `+kotlinContract, pytorchContract` (agent window) on `EngineCapabilities` |
| `common/types/.../Capability.kt:58,62` | `+*ContractRange` (readable) `+*ContractStamp` (artifact point) on `Requirements` |
| `common/types/.../CapabilityMatcher.kt:39` | `+` A→S range check `+` S→A stamp-containment check |
| `agent/factory/.../AgentFactory.kt:126-127` | `+2` `resourceOrNull` reads, `engine.copy(...)` |
| `agent/.../AgentRuntime` (pickup) | read frozen stamp `+` fail-closed `require(window.contains(stamp))` |
| `engine/kotlin/common/.../Serializer.kt:53-57,86-89` | `ProtoNumber(index+1)` + `isOptional`; drop unknown-index throw |
| `engine/api/agent/.../AgentEngine.kt:6-15` | source `@ProtoNumber` on `FederateContext` |
| `engine/{kotlin/common,pytorch/agent}/build.gradle.kts` | `+generate*ContractVersion` tasks (baked window files) |
| `engine/pytorch/python/compiler/.../__init__.py:57-59` | emit `state_schema.json` + write frozen `ArtifactStamp` sidecar |
| `engine/pytorch/agent/src/main/cpp/{safetensors,config,training_loop}.cpp` | header v2 + manifest write/forward/skip |
| `engine/pytorch/python/server/.../phases.py:154-162,217-246` | parse v2 header, bind by name, dual-read v1 |
| `tool/.../TaskRunCmd.kt:330-366` | stamp range + artifact point in `makeRequirements` (unconditional) |
| executor `GET /executor/v1/catalog` | `+kotlinContract, pytorchContract` (authoritative remote range) |
| `assigner/api/http/.../FleetBrowse.kt:7-45`, `assigner/core/.../FleetAggregator.kt` | `+`filter fields, `+byContract` tally, thread into `Requirements` |
| `tool/.../BrowseCmd.kt`, `FleetBrowseRenderer.kt` | two-pass "incompatible contract" vs "no agents" |
| **NEW** `:common:contract` | `WireProbe`/op-surface probe, golden harness, `SchemaSignature` diff, `ContractRange`, `ArtifactStamp` reader, manifests |
| **NEW** `engine/pytorch/python/{server,sdk}/tests/test_*contract*.py` | pytorch result + execution probes |

New source comments are one-line "why" only.
