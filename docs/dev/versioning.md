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
- **Part** — a named element in a facet (a public class, a message, a flag, a convention).
- **Probe** — a pure function projecting a part to a canonical, impl-independent **signature**, then hashing it (§2).
- **Snapshot** — the checked-in `{part → signature}` map: the surface at the last release.

- **`classify(prev, curr)`** → per-part `{ADDED, REMOVED, CHANGED}` × `{ADDITIVE, BREAKING}`, each with a human reason.
- **`derive(prevVersion, deltas)`** → the new version by **max severity**: any breaking → **major**; else any additive → **minor**; else **patch / none**. Pure and reproducible — same surface ⇒ same version.

---

## 2. The invariant that makes the number trustworthy: probes capture contract, not impl

An auto-version is only meaningful if it moves on *real surface changes* and stays still on refactors. So a probe never reads source text; it projects the declared surface:

- **structural** — reflect/serialize the declared shape → a normalized signature (public symbols + types + required-ness; wire tags + types). Normalizes away comments, formatting, declaration order that doesn't cross the boundary, private members, and method bodies.
- **behavioral** — hash the checked-in **spec assertion** (e.g. "`_min` reduces to the minimum"), **not** runtime output.

Consequence — the load-bearing rule: **an implementation change never moves the version.** It either still satisfies the surface (no event) or violates it (a failing conformance test → fix the code). A version bumps *only* when the declared shape or an asserted convention actually changes.

**Composition:** a component's surface includes whatever it re-exposes from its dependencies (a dependency type that appears in your public API is part of your surface — a breaking change there is breaking for you). Purely internal dependencies don't propagate.

---

## 3. Classification rules

| Change to the surface | Class |
|---|---|
| add a part (new symbol / message / flag) | additive |
| add an optional/defaulted field; widen an input; add a case to an open enum | additive |
| remove a part; remove a field; change a type; narrow an input | breaking |
| add a required field; reorder or rename a *positional* field | breaking |
| edit an asserted **convention** (structurally invisible to `classify`) | breaking by default |
| add a new probe (coverage grows) — can't prove the newly-covered surface was already stable | breaking by default |

**Conservative default + asymmetric override:** when `classify` can't *prove* a change compatible, it defaults to **breaking**. Escalating to breaking is always allowed; **downgrading to additive needs an explicit, reviewed justification**. You can never silently under-declare — over-versioning is recoverable, a missed break is not.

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
- The convention plugin attaches `computeVersion` / `checkVersion` / `regenSurface` to every opted-in module and stamps the derived version into the JAR/coordinate.

---

## 6. Tooling & lifecycle (local, no CI)

- **build** → compute surface, diff vs snapshot, `derive`, print the reasons (§4).
- **check** (`./gradlew check` / `pytest`, `check`-wired) → assert the recorded snapshot + version match the code; fail on unblessed drift. Enforced locally by a git **pre-push hook**; the same targets drop into CI later unchanged.
- **regen / release** → write the new snapshot + derived version + changelog, reviewed in one change. For behavioral facets you edit the asserted spec; a separate conformance test keeps impl honest.

The version is derived at build time; the snapshot and version history are checked in; a human only ever supplies a *justification* (for a downgrade or a new-probe baseline), never the number.

---

## 7. Two version shapes: point-semver vs compatibility-window

The same surface → probe → snapshot → classify → derive machinery produces two shapes, depending on how the component is consumed:

- **Point semver** — the default (a Maven library, the tool, most SDKs). One number; the major tells a consumer whether an upgrade is safe. Consumers choose when to move.
- **Runtime gate over the semver window** — for a **contract**: two sides that version *independently* and must interoperate *at runtime* (agent ↔ server). The window is **already in the number**: strict semver means everything within a major is mutually compatible, so `[min..max] = [MAJOR.0.0 .. current]`, read straight off the version — no separate history. The contract layer adds only (a) a **runtime gate** that refuses incompatible peers (`same major && producer ≤ consumer` per direction — semver is the convention, the gate is the enforcement), and (b) an **explicitly declared lower `min`** *only* when back-compat shims are deliberately retained across a major boundary (e.g. a server that dual-reads the previous wire format), widening the real window below the current major — the one fact the version number alone can't carry.

So: **everything gets auto-semver; contracts additionally get the window + gate.** The window/gate is a specialization, not a different system.

---

## 8. Applying it to IFED

| Component | Facets | Shape |
|---|---|---|
| **tool** | `cli` (flags), `config` (`task.yaml` schema) | point semver |
| **agent SDK** (`AgentFactory` + agent clients) | `api` (public client interfaces) | point semver (Maven-published) |
| **pytorch SDK** | `api` (`ifed.*`), `wire`, `convention`, execution surface | point semver for `api`; window + gate for `wire`/execution |
| **server transport** | `wire`, `convention` | window + gate |
| **services** (driver, assigner, executor, artifact-storage, api-gateway) | provided `api/http` + `api/temporal`, config | git-hash build id **+** derived semver; window + gate on agent-facing contracts (§9) |

The agent↔server contract — [`contract-versioning.md`](contract-versioning.md) — is the **window + gate** specialization of these principles for the `wire` / `convention` / execution facets. It is one application of this doc, not a separate scheme.

---

## 9. Services & deployment

A **service** (driver, assigner, executor, artifact-storage, api-gateway) carries **two orthogonal identifiers** — keep both, don't conflate:

- **Build identity** = the **git hash** — immutable: *which commit is this binary*. For traceability and rollback, **not** compatibility. (This is what you compute today.)
- **Release version** = **derived semver** over the service's **provided-contract surface** — its `api/http` + `api/temporal` modules (already separated) + config. The compatibility/promotion signal: major = a breaking change to a contract it serves; minor/patch = backward-compatible.

**Deploy** by git hash (exact identity). **Promote** by the release version + a compatibility check — the same semver window math (§7) applied at *planning time*: for each provided contract, the target version must sit inside the windows of its consumers.

- **service → service** (you control both): a major bump is fine with a **coordinated rollout** — the planner flags "consumers must move together."
- **service → agent fleet** (lags, uncontrolled): a major bump on an agent-facing contract strands agents, so those contracts use the runtime **window + gate** ([`contract-versioning.md`](contract-versioning.md)); the promote check reads the live fleet windows and refuses/flags.

So the two questions are answered separately and directly: *what to deploy* = the git hash; *is it safe to promote* = the release-version blast radius + the window check against what's in prod and the fleet. A green result means every provided contract still fits its consumers; a red one names the consumer and contract that would break.
