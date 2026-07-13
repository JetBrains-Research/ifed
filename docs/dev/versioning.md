# Automatic Versioning — Base Principles

A component's version is **not hand-authored**. It is derived by diffing the component's declared **surface** against the last released surface, classifying each change as additive or breaking, and applying semver. You edit code, build, and the tool tells you the new version **and why**. Applies to any versioned component — a Maven library (API surface), the CLI tool (flags + config schema), an SDK (API + wire + conventions), the server transport (wire).

Prior art for the shape of this: Elm's `elm bump`/`elm diff` (auto-semver from API diff — the model to copy for "the build tells you the version and why"), `buf breaking` (protobuf), `cargo-semver-checks` (Rust), Revapi / `binary-compatibility-validator` (JVM), Go `apidiff`/`gorelease`.

---

## 1. Model — five nouns, two verbs

- **Surface** — what consumers depend on; the component's observable contract. **Never the implementation.**
- **Facet** — a dimension of the surface. A component has one or more:
  - `api` — public symbols + signatures (a library)
  - `wire` — serialized message shapes (transport)
  - `convention` — asserted semantics (e.g. a reduction rule)
  - `config` / `cli` — flags and config schema (the tool)
  - `assembly` — the versions of the components + third-party deps it bundles (a deployable)
- **Part** — a named element in a facet (a public class, a message, a flag, a convention).
- **Probe** — a pure function projecting a part to a canonical, impl-independent **signature**, then hashing it (§2).
- **Snapshot** — the checked-in `{part → signature}` map: the surface at the last release.

- **`classify(prev, curr)`** → per-part `{ADDED, REMOVED, CHANGED}` × `{ADDITIVE, BREAKING}`, each with a human reason.
- **`derive(prevVersion, deltas)`** → the new version by **max severity across facets**: any breaking → **major**; else additive → **minor**; else an `assembly`-only change (a bundled dep moved) → **patch**; else none. Pure and reproducible — same surface ⇒ same version.

---

## 2. The invariant that makes the number trustworthy: probes capture contract, not impl

An auto-version is only meaningful if it moves on *real surface changes* and stays still on refactors. So a probe never reads source text; it projects the declared surface:

- **structural** — reflect/serialize the declared shape → a normalized signature (public symbols + types + required-ness; wire tags + types). Normalizes away comments, formatting, declaration order that doesn't cross the boundary, private members, and method bodies.
- **behavioral** — hash the checked-in **spec assertion** (e.g. "`_min` reduces to the minimum"), **not** runtime output.

Consequence — the load-bearing rule: **an implementation change never moves the version.** It either still satisfies the surface (no event) or violates it (a failing conformance test → fix the code). A version bumps *only* when the declared shape or an asserted convention actually changes.

**Coverage caveat:** behavioral protection is only as strong as the assertions you write. An op with a structural probe but *no* behavioral assertion is a documented **gap**, not "breaking by default" — a behavior change under a frozen structural signature with nothing asserting it produces *no* event. Track which parts have behavioral coverage, treat the rest as an explicit gap, and make behavioral goldens mandatory for anything whose output feeds a baked artifact.

**Composition — inclusion ≠ severity.** A component's surface includes both what it *re-exposes* from dependencies and what it *bundles*. A re-exposed dependency type (one that appears in your public API) rides in the `api` facet, so a breaking change there is breaking for you. A merely *bundled* dependency (an embedded engine, a client, a third-party lib) rides in the `assembly` facet: its version moving makes you **bump** (patch) — the build is different — but it does **not** make you *major* unless it also breaks your own surface or behavior. The dependency graph and the bundled versions are **reused from the build tool** (Gradle project deps + resolved coordinates), never hand-declared.

---

## 3. Classification rules

Each facet classifies by its own **policy**; the overall bump is the **max severity across facets**. The table is the `api`/structural policy; the `behavioral` policy is *any change → breaking* (the convention row); the `assembly` policy is *any bundled-dep version moved → patch* (a rebuild, contract unchanged).

| Change to the surface | Class |
|---|---|
| add a part (new symbol / message / flag) | additive |
| add an optional field whose default is **not observable** to the consumer (absent == default at the reader); widen an input | additive |
| add an optional field whose default **reaches the consumer** — e.g. a serializer with `encodeDefaults=true` (IFED's `Serializer.kt:16`) puts it on the wire, aggregated as a real value | breaking (see contract §3a) |
| add a case to an **open** enum (consumer has an else/default branch) | additive |
| add a case to a **closed/exhaustive** enum (`when` with no else — e.g. `ExecutionEngineType`, `ErrorCategory`) | breaking |
| remove a part; remove a field; change a type; narrow an input | breaking |
| add a required field; reorder or rename a *positional* field | breaking |
| edit an asserted **convention** (structurally invisible to `classify`) | breaking by default |
| add a new probe (coverage grows) — can't prove the newly-covered surface was already stable | breaking by default |
| a bundled dependency's version moved (`assembly` facet), surface + behavior unchanged | patch |

**Conservative default + asymmetric override:** when `classify` can't *prove* a change compatible, it defaults to **breaking**. Escalating to breaking is always allowed; **downgrading to additive needs an explicit, reviewed justification**. You can never silently under-declare — over-versioning is recoverable, a missed break is not.

**Bootstrap:** the *first* snapshot of a pre-existing surface is a **seed** — recorded at the current version with class *none*, no bump and no justification. "New probe → breaking" applies only to a probe added *later* over an already-managed surface, so first-time adoption and routine coverage growth don't manufacture false majors.

---

## 4. Derivation & explainability

`derive` is the whole point: you build and *read the answer*.

```
$ ./gradlew :agent:sdk:computeVersion
agent-sdk 2.4.0 → 3.0.0  (MAJOR)
  BREAKING  removed public method  com.…AgentClient.poll(String)
  ADDITIVE  added public method    com.…AgentClient.poll(String, Duration)
```

- The derived version becomes the artifact's version (Maven coordinate / baked file) — nothing hand-typed.
- The classified deltas are the changelog — machine-readable release notes for free.
- Reproducible: two builds of the same surface derive the same version.

---

## 5. Code organization

- A shared **versioning core** module (`:common:versioning`) owns `Facet` / `Probe` / `Signature` / `Snapshot`, `classify`, `derive`, `explain`, the snapshot JSON format, and the Gradle plugin/tasks.
- Each component **declares its facets and probes in one place** — a small `versioned { … }` descriptor — so the surface is explicit and a change to it is visible in review (CODEOWNERS-able). The surface is a *thing you declare*, not something implicit in the code.
- Probe *implementations* are per-ecosystem (JVM reflection/ABI; Python probe runner) but share the JSON snapshot format so cross-language components version uniformly.
- The convention plugin splits the lifecycle to fit Gradle ordering: at **configuration time** it reads the derived version from the checked-in snapshot and sets `project.version` (so the Maven coordinate exists before any task runs); at **task time** `checkVersion` recompiles the surface, re-derives, and fails if it disagrees with the checked-in number; `regen` rewrites the snapshot + version. A task action can't retro-stamp the coordinate — `version` is fixed at config time (cf. `kotlin-jvm.gradle.kts:12`).
- The **dependency graph is reused from the build tool**, not re-declared: the registry's edges are generated from Gradle project deps, and the runner topo-sorts them (leaves first) so an upstream bump cascades to dependents in one pass; third-party versions come from the resolved coordinates.

---

## 6. Tooling & lifecycle (local, no CI)

- **build** → compute surface, diff vs snapshot, `derive`, print the reasons (§4).
- **check** (`./gradlew check` / `pytest`, `check`-wired) → assert the recorded snapshot + version match the code; fail on unblessed drift. Enforced locally by a git **pre-push hook**; the same targets drop into CI later unchanged.
- **regen / release** → write the new snapshot + derived version + changelog, reviewed in one change. For behavioral facets you edit the asserted spec; a separate conformance test keeps impl honest.

Worked bless flow (the highest-friction moment — make it obvious):

```
# 1. you changed a wire type; the check fails with the remedy inline:
$ ./gradlew check
  FAIL  contract drift: pytorch.MetricsBundle signature changed
        intended? run ./gradlew regen, then commit the snapshot + manifest

# 2. regen re-derives and writes the manifest entry FROM classify (no hand-authoring):
$ ./gradlew regen
  pytorch 3.2.0 → 4.0.0  (BREAKING: added required field MetricsBundle.sample_count)
  wrote snapshot; appended manifest { version: 4.0.0, breaking: true }

# 3. only if classify is wrong (a semantic-only break it can't see) do you override:
$ ./gradlew regen -Pbreaking      # forces breaking; -Padditive downgrade needs a justification

# 4. commit snapshot + manifest + code together; check is green; the pre-push hook passes.
```

Regen generates the manifest entry *from* `classify`, so it always agrees — there is no hand-author-then-guess-and-recheck loop. You only ever type a *justification* for an override, never the entry itself.

The version is derived at build time; the snapshot and version history are checked in; a human only ever supplies a *justification* (for a downgrade or a new-probe baseline), never the number.

**Terminology:** the generic verb is **regen** and the artifact is the **snapshot**; the contract application names its instance `regenContractGolden` and calls the snapshot the *golden* — same thing.

**Migration from today's versions:** the hand-typed `VERSION` files (`agent/VERSION`, `engine/pytorch/python/VERSION`) are replaced by derived versions; their current values seed the first snapshot. Do **not** model a probe on `bridge-version.txt` — it hashes C++ *source* bytes (a build-cache key over impl), the exact anti-pattern §2 rejects; a contract probe hashes the *declared surface*, not source.

---

## 7. Two version shapes: point-semver vs compatibility-window

The same surface → probe → snapshot → classify → derive machinery produces two shapes, depending on how the component is consumed:

- **Point semver** — the default (a Maven library, the tool, most SDKs). One number; the major tells a consumer whether an upgrade is safe. Consumers choose when to move.
- **Runtime gate over the semver window** — for a **contract**: two sides that version *independently* and must interoperate *at runtime* (agent ↔ server). The window is **already in the number** — *given both sides ship tolerant, ignore-unknown readers* (the load-bearing invariant; e.g. the contract's delete-unknown-tag §4a / name-bound §4b decoders): everything within a major is then mutually compatible, so `[min..max] = [MAJOR.0.0 .. current]`, read straight off the version. Plain semver alone gives only *backward*-compat (a newer producer is safe for a consumer on an older minor); the older-reads-newer direction the window also needs comes from the tolerant reader, **not** from sharing a major. The contract layer adds (a) a **runtime gate** — with tolerant readers `same major` is sufficient (mutual); tighten to `producer ≤ consumer` per direction if you don't rely on forward-tolerance — and (b) an **explicitly declared lower `min`** *only* when back-compat shims are deliberately retained across a major (e.g. a server that dual-reads the previous wire format), widening the real window below the current major — the one fact the version number alone can't carry.

So: **everything gets auto-semver; contracts additionally get the window + gate.** The window/gate is a specialization, not a different system.

---

## 8. Applying it to IFED

| Component | Facets | Shape |
|---|---|---|
| **tool** | `cli` (flags), `config` (`task.yaml` schema) | point semver |
| **agent** (`agent:{api,core,factory}`; hive excluded) | `api` (construct/run surface), `behavioral`, `assembly` (bundled engines + clients + third-party) | assembly semver — bundled bumps → patch; own api break / behavior change → major |
| **pytorch SDK** | `api` (`ifed.*`), `wire`, `convention`, execution surface | point semver for `api`; window + gate for `wire`/execution |
| **server transport** | `wire`, `convention` | window + gate |
| **services** (driver, assigner, executor, meter, api-gate) | provided-contract modules (`api/*`), config | git-hash build id **+** derived semver per env (stgn + prod); window + gate on agent-facing contracts (§9) |
| **libraries** (agent-sdk, pytorch-sdk, the engine/transport contracts) | published surface | derived semver; released to prod only (Maven / PyPI) |

**Worked example — agent-sdk.** Versioned unit = `:agent:factory` (the `agent-sdk` component; `agent:hive` is the test harness, excluded). Facets: `api` (factory's own construct/run surface **plus the re-exposed `api`-scoped deps** — e.g. `dataset:api`, `agent:api` — so a break in a re-exposed dep majors the agent), `behavioral` (asserted agent behaviors), and `assembly` (only the **`implementation`-scoped** deps it bundles: `agent:core`, engines, clients, third-party — versions from Gradle + the internal components' `versions/*.json`). Inclusion ≠ severity: an internal engine or dependency bump makes the agent **patch** (rebuilt, same contract); it goes **major** only when its own construct/run surface breaks or an asserted behavior changes. Engine components are versioned first (topo order), so an engine bump cascades into the agent's `assembly` facet as a patch in the same run.

The agent↔server contract — [`contract-versioning.md`](contract-versioning.md) — is the **window + gate** specialization of these principles for the `wire` / `convention` / execution facets. It is one application of this doc, not a separate scheme.

---

## 9. Services & deployment

A **service** (driver, assigner, executor, artifact-storage, api-gateway) carries **two orthogonal identifiers** — keep both, don't conflate:

- **Build identity** = the **git hash** — immutable: *which commit is this binary*. For traceability and rollback, **not** compatibility. (This is what you compute today.)
- **Release version** = **derived semver** over the service's **provided-contract modules** (`api/*`) + config. The compatibility/promotion signal: major = a breaking change to a contract it serves; minor/patch = backward-compatible. (Today only `driver` and `assigner` split into `api/http` + `api/temporal`; `executor` and `artifact-storage` have a flat `api`, and `api-gateway` is a transport-only router with no provided `api/*` surface — the split is a prerequisite for those.)

**Deploy** by git hash (exact identity). **Promote** by the release version + a compatibility check — the same semver window math (§7) applied at *planning time*: for each provided contract, the target version must sit inside the windows of its consumers.

- **service → service** (you control both): a major bump is fine with a **coordinated rollout** — the planner flags "consumers must move together."
- **service → agent fleet** (lags, uncontrolled): a major bump on an agent-facing contract strands agents, so those contracts use the runtime **window + gate** ([`contract-versioning.md`](contract-versioning.md)); the promote check reads the live fleet windows and refuses/flags.

So the two questions are answered separately and directly: *what to deploy* = the git hash; *is it safe to promote* = the release-version blast radius + the window check against what's in prod and the fleet. A green result means every provided contract still fits its consumers; a red one names the consumer and contract that would break.
