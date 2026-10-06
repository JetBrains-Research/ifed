# IFED Telemetry Design — Metrics-First, Traces-Ready

Status: implementation-ready architecture. Backend is **self-hosted kube-prometheus-stack (Prometheus Operator + Prometheus + Grafana + kube-state-metrics + node-exporter)** deployed in-cluster via Helm in prod, and **vanilla Prometheus + Grafana via docker-compose** locally — the *same* software both sides, one shared dashboard. App-side instrumentation is backend-agnostic (Micrometer `/metrics` on port 8000, Temporal SDK metrics scope). Every backend claim below carries a verification verdict `[rN]`; app-side claims carried over from the prior design keep their original `[cN]` annotations.

Verified repo state as of this design:
- `common/server/src/main/kotlin/HttpServer.kt::createServer` (signature at line 78) installs ContentNegotiation/Compression/StatusPages/CallId/CallLogging today; **no MicrometerMetrics, no `/metrics`**.
- `common/worker/src/main/kotlin/WorkerService.kt::createWorkflowClient` builds `WorkflowServiceStubsOptions.newBuilder().setChannel(channel)` only — **no `.setMetricsScope(...)`**. `client` is a property initialized before `httpServer`.
- `gradle/libs.versions.toml`: `ktor = "3.0.1"`, `temporal = "1.32.1"`, **no micrometer entry**. `buildSrc/.../kotlin-jvm.gradle.kts:30` hard-codes `platform("io.grpc:grpc-bom:1.65.1")` (the precedent for BOM pinning outside the catalog).
- `temporal/{stgn,prod}/values.yaml`: `prometheus.enabled: false`, `grafana.enabled: false` (disable the chart's *bundled* subcharts); Temporal chart pinned to `--version 0.73.2` in `temporal/{env}/upgrade.sh`.
- All app services + Temporal deploy to k8s namespace **`default`** (`script/common/upgrade.sh:1` `NAMESPACE:=default`; no per-service override). Each service has `helm/{Chart.yaml,defaults.yaml,templates/{deployment,service,serviceaccount}.yaml}`.
- Each Service (driver/assigner/executor) is **ClusterIP on port 8000 with the port already named `http`**, but has **no `metadata.labels`** (only `metadata.name`). agent-hive has **no Service** and no `containerPort`; auth-apikey (release `oauth-apikey`) is ClusterIP on **4183** named `http`.
- **No `monitoring/` dir, no ServiceMonitor/PodMonitor template, no app `/metrics` endpoint, no local compose Prometheus/Grafana exist yet** — Phases 1–2 add the app instrumentation + local stack; this document specifies the prod backend that consumes them.
- **No cluster/Terraform monitoring change is required** — the Prometheus Operator runs in-cluster (this replaces the old GMP `managed_prometheus` step; `infra/` is untouched).

---

## 1. Architecture overview

One Prometheus text endpoint (`GET /metrics` on the existing app port **8000**) per JVM, backed by a Micrometer `PrometheusMeterRegistry`. Both environments run the SAME software (Prometheus + Grafana); prod runs it in-cluster via the Prometheus Operator, local via docker-compose. Parity hinges on a shared datasource uid.

```
                    ┌──────────────────── IFED JVM (driver / assigner / executor) ────────────────────┐
                    │  Ktor MicrometerMetrics ──▶ appRegistry (ktor_*, jvm_*, ifed_*)                  │
                    │  Temporal SDK Tally scope ─▶ temporalRegistry (temporal_*)   [dedicated, §2]     │
                    │  GET /metrics  ──▶  appRegistry.scrape() ⧺ temporalRegistry.scrape()  (0.0.4)    │
                    └────────────────────────────────────┬────────────────────────────────────────────┘
                                                          │  ClusterIP Service :8000 port "http", path /metrics
   PROD (GKE, ns=monitoring)                              │                    LOCAL (docker-compose, net=local)
 ┌───────────────────────────────────────────┐           │           ┌────────────────────────────────────────┐
 │ Prometheus Operator (Deployment)            │          │           │ prometheus (prom/prometheus)             │
 │   watches ServiceMonitor CRs (per service), │◀─ scrape ┼─ scrape ─▶│   static_configs: driver/assigner/...    │
 │   selector = label release: monitoring      │ endpoints│           │   :8000/metrics @30s                     │
 │        │                                     │          │           │        │                                 │
 │        ▼                                     │          │           │        ▼                                 │
 │ Prometheus (StatefulSet, PD-SSD TSDB)        │          │           │  local TSDB                              │
 │   nsSelector {} = all ns (default, temporal),│          │           │                                          │
 │   30d retention / 50Gi                       │          │           │        │                                 │
 │        │                                     │          │           │        ▼                                 │
 │        ▼                                     │          │           │  grafana (grafana/grafana)               │
 │ Grafana (Deployment, dashboard + ds sidecar) │          │           │                                          │
 └────────┼────────────────────────────────────┘          │           └────────┼───────────────────────────────┘
          ▼                                                                      ▼
   datasource uid=ifed-telemetry                                          datasource uid=ifed-telemetry
   url=http://monitoring-prometheus:9090                                url=http://prometheus:9090
          └──────────────────────────────────┬───────────────────────────────────┘
                                              ▼
              ONE dashboard JSON — panels bind to datasource **uid `ifed-telemetry`**, never a URL.
              SAME software (Prometheus + Grafana) both sides; only the datasource URL differs.
```

The parity hinge: dashboards bind to the **datasource uid**, and both environments provision a datasource with the identical uid `ifed-telemetry`. Only the provisioned URL differs (local `http://prometheus:9090` vs prod `http://monitoring-prometheus:9090`). There is no managed frontend, no external query proxy, and no cloud-managed metrics store — Prometheus owns the TSDB in both places.

---

## 2. Instrumentation choke points — exact files & minimal wiring

### 2.1 New leaf module `common:telemetry`
`settings.gradle.kts` — add `include("common:telemetry")` alongside the other `common:*` includes.

`common/telemetry/build.gradle.kts` (no Ktor, no Temporal — keeps it usable from agent/engine modules):
```kotlin
plugins { id("buildsrc.convention.kotlin-jvm") }
dependencies {
  api(platform(libs.micrometerBom))       // 1.13.6 — aligns every micrometer-* module [c3]
  api(libs.micrometerCore)
  api(libs.micrometerRegistryPrometheus)
}
```

`common/telemetry/src/main/kotlin/AppTelemetry.kt` — singleton, initialized once per process:
```kotlin
object AppTelemetry {
  lateinit var appRegistry: PrometheusMeterRegistry       // ktor_*, jvm_*, ifed_*
  lateinit var temporalRegistry: PrometheusMeterRegistry  // temporal_* — dedicated [corrected: c6]
  fun init(service: String) { /* create both with commonTags("service", service); bindJvm(); MeterFilters */ }
  fun scrapeAll(): String = appRegistry.scrape() + temporalRegistry.scrape()  // safe: disjoint metric families
}
```
Package is **`io.micrometer.prometheusmetrics`** (`PrometheusMeterRegistry`, `PrometheusConfig`) — NOT the legacy `io.micrometer.prometheus` [confirmed c4]. The single init seam is `WorkerService`'s `init { AppTelemetry.init(serviceName.lowercase()) }`, which covers driver/assigner/executor/meter before their `httpServer`/`client` properties initialize (sidestepping Kotlin property init-order hazards); non-`WorkerService` services (auth/apikey, agent/hive) init inline per §2.4/§2.5. `init` is idempotent (`@Synchronized` + `isInitialized` guard), so it is safe to call from either path. `ifed_build_info`'s `version` tag is read from a generated `ifed-build-version.txt` classpath resource produced by a `generateVersionInfo` Gradle task (mirrors `agent/core`'s version-baking task), falling back to `"unknown"` when the resource is absent (e.g. tests running off the classes dir).

**Why two registries:** the Temporal SDK reporter registers `temporal_*` meters with tag-key sets that Micrometer/Prometheus rejects on a shared registry (`IllegalArgumentException` on inconsistent tag keys) [c6 correction]. Giving Temporal its own `PrometheusMeterRegistry` and concatenating scrapes at `/metrics` avoids it cleanly (the two use disjoint name prefixes, so concatenated exposition is valid). See §11 open question OQ-3 for the shared-registry alternative.

### 2.2 HTTP RED + JVM — `common/server/src/main/kotlin/HttpServer.kt`
Add a plain `telemetry: Boolean` gate (the route always serves the global `AppTelemetry.scrapeAll()`, so a nullable registry param would be a false abstraction — see the review history) and wire the plugin + route inside the existing `embeddedServer` application block:
```kotlin
fun createServer(port: Int, /* … */, telemetry: Boolean = false, routes: Application.() -> Unit = {}) =
  embeddedServer(Netty, /* … */) {
    /* existing plugins unchanged */
    if (telemetry) {
      install(MicrometerMetrics) {
        registry = AppTelemetry.appRegistry
        distinctNotRegisteredRoutes = false   // REQUIRED: bound 404 route cardinality [corrected: c2]
        meterBinders = emptyList()            // JVM binders bound once in AppTelemetry.init [OQ-5]
      }
    }
    // existing routing { get("/") { respondText("Ok") } } gains:
    if (telemetry) get("/metrics") { call.respondText(AppTelemetry.scrapeAll(), ContentType.parse("text/plain; version=0.0.4; charset=utf-8")) }
  }
```
Keeping `common:telemetry` off `createServer`'s public signature means only metrics-emitting modules (not e.g. `tool`) need it on their classpath.
Add `/metrics` (and keep `/`) in the CallLogging filter so scrapes don't spam logs. This lights up **driver, assigner, executor, meter** in one edit (they call `createServer(..., telemetry = true)` via `WorkerService`); the **tool Simulator** uses the `telemetry = false` default and does NOT serve `/metrics` (nor init `AppTelemetry`), so the in-proc Simulator never double-registers — see §11.

### 2.3 Temporal SDK metrics — `common/worker/src/main/kotlin/WorkerService.kt::createWorkflowClient`
Chain one call onto the existing builder:
```kotlin
// RootScopeBuilder.reportEvery(Duration) already returns the Scope — no .build(); tally Duration takes a Double
telemetryScope = RootScopeBuilder()
  .reporter(MicrometerClientStatsReporter(AppTelemetry.temporalRegistry))  // shipped in temporal-sdk 1.32.1 [c5]
  .reportEvery(com.uber.m3.util.Duration.ofSeconds(10.0))                // tally Duration (Double), NOT java.time [corrected: c10]
val serviceStubsBuilder = WorkflowServiceStubsOptions.newBuilder()
  .setChannel(channel)
  .setMetricsScope(telemetryScope)   // propagates client→WorkerFactory→all Workers; no WorkerFactoryOptions change [confirmed c6]
```
`reportEvery` must be **≤ the scrape interval** (≤30s) or gauges/counters go stale between scrapes [confirmed c10]. Store `telemetryScope` as a field and `close()` it in `stop()` **after** `factory.shutdown()` — it owns a non-daemon scheduler thread that otherwise leaks per instantiation. Pass `telemetry = true` into the `createServer(...)` call in the constructor. This single edit lights up worker/workflow/activity/gRPC SDK metrics for driver+executor; the assigner (client-only) still gets `temporal_request*` gRPC metrics.

### 2.4 auth/apikey — `auth/apikey/src/main/kotlin/Main.kt`
Bypasses `createServer` (raw `embeddedServer`) [confirmed c14], so instrument inline: add `common:telemetry` + `ktorServerMetricsMicrometer` deps, call `AppTelemetry.init("auth-apikey")` in `main()`, `install(MicrometerMetrics){ registry = AppTelemetry.appRegistry; distinctNotRegisteredRoutes = false; meterBinders = emptyList() }`, add `get("/metrics")`. (Whether this third-party proxy actually serves useful app metrics is unverified — it only exposes `/ping`/4183 today; see §11.)

### 2.5 agent/hive — `agent/hive/src/main/kotlin/Start.kt` (opt-in metrics server)
Hive has no HTTP listener (readiness = `/tmp/agent-hive-engines-ready` file marker). Add an opt-in server gated by env. Since hive is a non-Ktor module, it calls the `startTelemetryServer` helper in `common:server` (which wraps `createServer(..., telemetry = true).start(wait = false)`) so no Ktor types leak onto hive's classpath:
```kotlin
AppTelemetry.init("agent-hive")
System.getenv("IFED_TELEMETRY_PORT")?.toIntOrNull()?.let { startTelemetryServer(it) }   // Start.kt
```
Set `IFED_TELEMETRY_PORT: 8000` in the hive's docker-compose env and add `agent-hive:8000` to `prometheus.yml`. Keep it **unset by default** so local CLI multi-hive runs and tests don't fight over ports. As implemented this exposes JVM/runtime metrics for the hive process; the agent *domain* meters (`ifed_agent_task_*`, `ifed_agent_gpu_available`) are the agent-side of Phase 2. The assigner-side authoritative error counter (§3) makes hive scrapeability secondary.

### 2.6 Artifact coordinates & versions (all verified)
`gradle/libs.versions.toml`:
```toml
[versions]
micrometer = "1.13.6"     # == the micrometer-core version ktor 3.0.1 declares [confirmed c1]
[libraries]
micrometerBom                = { module = "io.micrometer:micrometer-bom", version.ref = "micrometer" }
micrometerCore               = { module = "io.micrometer:micrometer-core" }               # from BOM
micrometerRegistryPrometheus = { module = "io.micrometer:micrometer-registry-prometheus" } # from BOM
ktorServerMetricsMicrometer  = { module = "io.ktor:ktor-server-metrics-micrometer-jvm", version.ref = "ktor" }
```
- `io.ktor:ktor-server-metrics-micrometer-jvm:3.0.1` → transitively `io.micrometer:micrometer-core:1.13.6` [confirmed c1].
- `io.micrometer:micrometer-registry-prometheus:1.13.6` → `io.prometheus:prometheus-metrics-core:1.2.1`; `PrometheusMeterRegistry.scrape()` returns Prometheus text, no servlet dep [confirmed c4]. **This is a separate artifact** — temporal-sdk only supplies `micrometer-core` (at 1.9.9), never a Prometheus registry [corrected: c5].
- Temporal→Micrometer bridge (`io.temporal.common.reporter.MicrometerClientStatsReporter`, `com.uber.m3:tally-core:0.13.0`) is already transitive via `temporal-sdk` — no new artifact [confirmed c5].
- **Version pin is load-bearing:** temporal-sdk pins `micrometer-bom:1.9.9` (old `io.micrometer.prometheus` package + Prometheus 0.x client); Ktor pins `micrometer-core:1.13.6`. Gradle already resolves to 1.13.6, but the BOM pin **aligns `micrometer-registry-prometheus` to 1.13.6** so you get the modern `io.micrometer.prometheusmetrics` package, and locks against future drift [corrected: c3, c5]. The `MicrometerClientStatsReporter` (compiled against 1.9.x) is binary-compatible at 1.13.6 — verified by bytecode [confirmed c3]. Add it in `buildSrc/.../kotlin-jvm.gradle.kts` mirroring the gRPC-BOM line (the `libs.*` accessor is unavailable in the precompiled plugin):
  ```kotlin
  add("implementation", platform("io.micrometer:micrometer-bom:1.13.6"))
  ```

---

## 3. Metric catalog

`service` is a common tag on every series (set via `commonTags`). Micrometer exports the Ktor `ktor.http.server.requests` Timer as `ktor_http_server_requests_seconds_{count,sum,bucket,max}`.

### HTTP / RED — from Ktor plugin (auto, §2.2)
| name | type | labels | emitted from | purpose |
|---|---|---|---|---|
| `ktor_http_server_requests_seconds` | histogram (Timer) | service, method, route, status, address, throwable | `HttpServer.kt` MicrometerMetrics | request rate, 5xx error ratio, p50/p95/p99 per templated route |
| `ktor_http_server_requests_active` | gauge | service, address | same | in-flight requests (assigner long-poll saturation) |

`route` = templated path (`/driver/v1/tasks/{task-id}`) for matched routes; **`distinctNotRegisteredRoutes=false` collapses unmatched/404 to `"n/a"`** [corrected: c2]. `address` = server local bind host:port (bounded) and `throwable` = exception class (bounded) — dropping `address` is cosmetic, not a cardinality fix [corrected: c2].

### JVM / USE — Micrometer binders, bound once in `AppTelemetry.init` (§2.1)
| name | type | labels | purpose |
|---|---|---|---|
| `jvm_memory_used_bytes` / `jvm_memory_max_bytes` | gauge | service, area, id | heap/non-heap utilization |
| `jvm_gc_pause_seconds` | timer | service, action, cause | GC pause pressure |
| `jvm_threads_live_threads` / `jvm_threads_states_threads` | gauge | service, state | thread saturation |
| `process_cpu_usage` / `system_cpu_usage` | gauge | service | CPU utilization |
| `process_files_open_files` / `process_files_max_files` | gauge | service | FD saturation (executor UDS sandbox workers, Netty) |
| `jvm_classes_loaded_classes`, `process_uptime_seconds` | gauge | service | classloader / uptime |

Binders: `JvmMemoryMetrics`, `JvmGcMetrics`, `JvmThreadMetrics`, `ClassLoaderMetrics`, `ProcessorMetrics`, `FileDescriptorMetrics`, `UptimeMetrics`. Exact exported names to confirm at 1.13.6 (OQ-6, low risk).

### Temporal SDK — auto via Tally scope (§2.3), into `temporalRegistry`
Names carry `_seconds` (Java SDK) and `_total`; histogram **buckets are emitted by default** — the reporter calls `publishPercentileHistogram(true)` internally, so p95 works with no MeterFilter [corrected: c8]. Tags are all bounded; never `run_id`/`workflow_id` [confirmed c7].

| name | type | labels | purpose |
|---|---|---|---|
| `temporal_activity_schedule_to_start_latency_seconds` | histogram | service, namespace, task_queue, activity_type | executor backlog — best "need more executors" signal |
| `temporal_workflow_task_schedule_to_start_latency_seconds` | histogram | service, namespace, task_queue | driver workflow backlog (`workflow_type` present but `="none"` here — do not group by it) [corrected: c7] |
| `temporal_worker_task_slots_available` | gauge | service, namespace, task_queue, worker_type | worker saturation; sustained 0 = bottleneck |
| `temporal_activity_execution_latency_seconds` | histogram | service, namespace, task_queue, activity_type | init/prepare/aggregate/finalize server compute latency |
| `temporal_activity_execution_failed_total` | counter | service, namespace, task_queue, activity_type, exception, failure_reason | executor phase failures per attempt |
| `temporal_workflow_task_execution_failed_total` | counter | service, namespace, task_queue, workflow_type | workflow-task failures ≈ non-determinism after a bad deploy — alert on any nonzero |
| `temporal_workflow_completed_total` / `temporal_workflow_failed_total` | counter | service, namespace, workflow_type | **authoritative** task/iteration lifecycle throughput (replaces unsafe in-workflow counters) |
| `temporal_workflow_endtoend_latency_seconds` | histogram | service, namespace, workflow_type | full task/iteration wall-clock |
| `temporal_sticky_cache_hit_total` / `temporal_sticky_cache_miss_total` | counter | service | replay/cache efficiency |
| `temporal_request_failure_total` / `temporal_long_request_failure_total` | counter | service, namespace, operation | SDK↔server gRPC health (the only Temporal metrics the assigner emits) |
| `temporal_request_latency_seconds` / `temporal_long_request_latency_seconds` | histogram | service, namespace, operation | gRPC / long-poll latency |

Extra bounded tags `exception`, `poller_type`, `failure_reason` also appear [corrected: c7].

### Temporal SERVER — scraped separately via the Prometheus Operator ServiceMonitor (§7)
Persistence latency, history shard health, matching task-queue backlog, frontend gRPC rate/errors — from the Temporal server pods' native Prometheus endpoint.

### Domain — task lifecycle (side-effect-safe sites only)
| name | type | labels | emitted from | purpose |
|---|---|---|---|---|
| `ifed_execution_phase_duration_seconds` | histogram | service, phase, engine, gpu, result | `executor/core/.../ExecutionActivityImpl.kt` (activity ctx — no replay) | per-phase server compute duration + outcome |
| `ifed_iteration_submissions_aggregated` | distribution summary | service, engine | `ExecutionActivityImpl.aggregate` (`agentStatePaths.size`) | agent contributions actually aggregated |
| `ifed_task_completed_total` | counter | service, engine, result | driver HTTP handler / finalize activity — **NOT workflow body** | task success/failed/aborted throughput |
| `ifed_iteration_phase_total` (optional) | counter | service, phase | `FederatedIterationWorkflowImpl` via `Workflow.getMetricsScope()` only [c9] | iteration phase transitions (replay-safe) |

`phase ∈ {INIT,PREPARE,AGGREGATE,FINALIZE}`, `engine ∈ {KOTLIN,PYTORCH}`, `gpu ∈ {cpu,cuda,mps}`, `result ∈ {success,failure}`. Lifecycle counts come primarily from the Temporal `temporal_workflow_*` counters above; any counter inside workflow code MUST use `Workflow.getMetricsScope()` (returns a replay-aware `com.uber.m3.tally.Scope`, **not** a Micrometer meter) [corrected: c9].

### Domain — agent assignment (assigner, plain registry)
| name | type | labels | emitted from | purpose |
|---|---|---|---|---|
| `ifed_assigner_waiting_agents` | gauge | service | `AssignerCore` (bind `AgentRegistry.count`) | long-poll queue depth of parked agents |
| `ifed_assigner_assignments_total` | counter | service, result | `AssignerCore.assign` / poller | assignment throughput & rejection (`result ∈ {assigned,empty,rejected_capacity}`; last = `TooManyAgentsException`) |
| `ifed_longpoll_in_flight` | gauge | service, endpoint | `AssignerService.kt` handlers | in-flight long-polls; also excludes 600s holds from RED panels (`endpoint ∈ {request,propose,submit}`) |

### Domain — errors (ErrorCategory × ErrorPhase)
| name | type | labels | emitted from | purpose |
|---|---|---|---|---|
| `ifed_agent_abort_reports_total` | counter | service, phase, category | `assigner/server/.../AssignerService.kt` `/task:abort` handler (ingest, before Temporal fan-out) | **AUTHORITATIVE** error taxonomy, always scrapeable; 4×9 = 36 series |
| `ifed_agent_task_failures_total` | counter | service, phase, category, engine | `agent/core/.../AgentRuntime.kt::recordFailure` (mirror, only when hive `METRICS_PORT` set) | agent-side taxonomy at classification point |

`phase = ErrorPhase {FEDERATE,PROPOSE,UPLOAD,SUBMIT}`, `category = ErrorCategory {DATASET_UNAVAILABLE, ENGINE_CRASH, NETWORK, TIMEOUT, OUT_OF_MEMORY, SANDBOX_FAILURE, CHECKSUM_FAILED, INVALID_CONFIG, UNKNOWN}`. Increment in the **HTTP handler**, never by reading `getAbortStats` (workflow state re-executes on replay) [confirmed c9].

### Domain — sandbox / engine (executor, on behalf of socket-only workers)
| name | type | labels | emitted from | purpose |
|---|---|---|---|---|
| `ifed_sandbox_workers_busy` / `ifed_sandbox_workers_total` | gauge | service | `engine/sandbox/pool/.../WorkerPool.kt` | sandbox pool saturation |
| `ifed_sandbox_worker_acquire_wait_seconds` | timer | service | `WorkerPool.acquireWorker` (all-busy wait) | leading indicator before phase latency degrades |
| `ifed_sandbox_spawn_total` | counter | service, engine, result | `SandboxServerEngineFactory` / pool | worker spawn success/failure |

### Domain — artifact I/O (metering decorator)
| name | type | labels | emitted from | purpose |
|---|---|---|---|---|
| `ifed_artifact_transfer_seconds` | timer | service, op, backend, result | decorator in `artifactStorage/factory/.../StorageFactory.kt` | up/download latency (often the real phase-time component) |
| `ifed_artifact_bytes_total` | counter | service, op, backend | same decorator | transfer volume |

`op ∈ {upload,download}`, `backend ∈ {gcs,fs,http}`, `result ∈ {success,failure}`.

### Domain — agent-side (hive, opt-in)
| name | type | labels | emitted from | purpose |
|---|---|---|---|---|
| `ifed_agent_task_duration_seconds` | histogram | service, phase, engine, result | `AgentRuntime.kt` | agent per-phase latency & success rate |
| `ifed_agent_task_result_total` | counter | service, result | `AgentRuntime.kt` (round/submit) | throughput, accept/decline (`result ∈ {success,declined,failed}`) |
| `ifed_agent_gpu_available` | gauge (0/1) | service, device | agent startup / `Start.kt` | fleet GPU availability (`device ∈ {cpu,cuda,mps}`) |

### Meta
| name | type | labels | source | purpose |
|---|---|---|---|---|
| `ifed_build_info` | gauge=1 | service, version | `AppTelemetry.init` (`version` tag from the generated `ifed-build-version.txt` classpath resource via the `generateVersionInfo` Gradle task; `"unknown"` fallback) | deploy↔metric correlation, version join |
| `up`, `scrape_samples_scraped` | gauge | (target labels) | Prometheus collector | scrape health / target-down alerting |

---

## 4. Cardinality rules

Prometheus cost is **RAM + disk + query latency**, all driven by **active-series count** — not per-sample billing. Head memory scales ~7.5–8 KiB per active series (a conservative planning figure; the core data structure is ~3 KiB) [r0c7]; on-disk blocks scale ~1.5–2 bytes/sample where samples ≈ `active_series × (2,592,000 / interval_seconds)` per 30 d; and PromQL evaluation cost scales with the number of series a query touches. Histogram-heavy metrics multiply series per bucket, so they hit all three at once. Every unique label-value combination is another active series held in the head for as long as it is exported — a stray unbounded label is a slow OOM, not a line item.

**FORBIDDEN as labels (hard rule):**
- `task_id`, `iteration_id`, `workflow_id`, `run_id`, `agent_id`, `session_id` — unbounded, one series per entity.
- `population` — user-defined, unbounded.
- dataset names, plan names, file paths, checksums — user/data-derived.
- raw request URI / raw route (the Ktor 404 trap — **must** set `distinctNotRegisteredRoutes=false`) [corrected: c2].
- host / pod IP / client address as an *application* label (the ServiceMonitor target already attaches `instance`/`pod`/`namespace`; see §5).
- free-form error messages or stack traces (the error pipeline is already reduced to the bounded `ErrorCategory`/`ErrorPhase` enums — use those).

**ALLOWED (all finite, closed sets):** `service`, templated `route`, `status`, `engine`(3), federated `phase`(4), error `phase`(4), `category`(9), `gpu`/`device`(3), `result`, `backend`(3), `op`(2), `worker_type`, `task_queue`, `activity_type`, `workflow_type`, `operation`, `namespace`. Total domain+HTTP+JVM series stay in the low thousands cluster-wide — comfortably inside the modeled 10k–50k active-series envelope (§5 sizing).

**NOT intrinsically finite — bounded by a MeterFilter:** `method` is the raw, attacker-controlled HTTP verb (`distinctNotRegisteredRoutes=false` bounds only `route`). `AppTelemetry` normalizes any non-standard verb to `OTHER` (map filter) and caps the `method` tag on `ktor.http.server.requests` via `maximumAllowableTags(..., 12, deny())`, so it stays a small closed set in practice.

**Histogram bucket control:** Temporal timers ship `publishPercentileHistogram(true)` → ~73–74 buckets per timer/tag combo by default [corrected: c8]. Register a `MeterFilter` matching `temporal_*` (and the Ktor timer) that sets `minimumExpectedValue`/`maximumExpectedValue` (or explicit SLO buckets) to trim bucket cardinality. This is a **memory/query-performance control, not a correctness requirement** — p95 works either way; the payoff is smaller head RAM, smaller TSDB blocks, and faster `histogram_quantile` evaluation. Also `MeterFilter.deny` the `/` and `/metrics` self-scrape routes so they don't inflate request-rate panels.

**Gotcha — the Ktor timer needs buckets turned ON.** Unlike the Temporal reporter, Ktor's `MicrometerMetrics` does **not** call `publishPercentileHistogram(true)`, so `ktor_http_server_requests_seconds_bucket` is never emitted and the "HTTP p95 by route" panel shows *No data*. Enable it with a `configure` `MeterFilter` that merges `DistributionStatisticConfig.builder().percentilesHistogram(true)` for `ktor.http.server.requests` (the `minExpected`/`maxExpected` bounds above then keep the bucket count in check). The `_count`/`_sum`/`_max` series exist without this — only `histogram_quantile` needs the buckets.

---

## 5. Prod topology — self-hosted kube-prometheus-stack + in-cluster Grafana

**No cluster/Terraform change.** The Prometheus Operator runs in-cluster; there is no managed-collection flag and no `infra/modules/kube-cluster/main.tf` edit — this replaces the old GMP `monitoring_config { managed_prometheus }` step entirely.

**Helm release — new vendored-chart dir `monitoring/`, mirroring `temporal/`:**
```
monitoring/
  stgn/{values.yaml,upgrade.sh,uninstall.sh}
  prod/{values.yaml,upgrade.sh,uninstall.sh}
```
Release name `monitoring`, namespace `monitoring`. This is NOT a per-service chart (no image build → `helm_deploy` in `script/common/upgrade.sh` does not apply); model it on `temporal/{env}/upgrade.sh`. `upgrade.sh` sources `script/common/upgrade.sh`, sets `IFED_ENV`, calls `ensure_kube_context`, adds the repo, syncs the Grafana admin secret into ns `monitoring`, then installs the pinned chart:
```bash
#!/bin/bash
set -e
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../../script/common/upgrade.sh"
export IFED_ENV=stgn
ensure_kube_context
export NAMESPACE=monitoring                       # override the 'default' from common (secret + release ns)
helm repo add prometheus-community https://prometheus-community.github.io/helm-charts || true
helm repo update prometheus-community
GCP_SECRET_NAME=ifed-stgn-grafana-admin K8S_SECRET_NAME=grafana-admin \
  K8S_SECRET_MAPPINGS=("user=user" "password=password") sync_gcp_secret_json
helm upgrade --install monitoring prometheus-community/kube-prometheus-stack \
  --version 87.10.1 --namespace monitoring --create-namespace \
  --values "$SCRIPT_DIR/values.yaml" --wait --timeout 10m
```
Pin `--version 87.10.1` — appVersion `v0.92.1` (= Prometheus Operator v0.92.1), sub-charts grafana 12.7.2 / kube-state-metrics 7.5.1 / prometheus-node-exporter 4.55.0 [r0c0]. The chart deploys: Operator (Deployment) + Prometheus (StatefulSet) + Grafana (Deployment, with the `grafana-sc-dashboard` + `grafana-sc-datasources` kiwigrid/k8s-sidecar containers) + kube-state-metrics + node-exporter (DaemonSet) + CRDs. Disable Alertmanager and the windows exporter initially to shrink footprint.

**Values highlights** (`monitoring/stgn/values.yaml`; prod identical except the HA/storage notes below):
```yaml
fullnameOverride: monitoring                 # stable, short service names
alertmanager:                { enabled: false }   # enable later for paging
windowsMonitoring:           { enabled: false }
prometheus-windows-exporter: { enabled: false }
crds:
  enabled: true
  upgradeJob: { enabled: true }              # Helm does NOT auto-upgrade CRDs on `helm upgrade` (verify key @87.10.1)
prometheus:
  prometheusSpec:
    serviceMonitorSelectorNilUsesHelmValues: true   # chart injects selector matchLabels{release: monitoring}
    serviceMonitorNamespaceSelector: {}             # {} = ALL namespaces (apps + temporal live in 'default')
    retention: 30d
    retentionSize: "40GB"                           # MUST be < storage request (WAL/head/compaction headroom)
    walCompression: true
    replicas: 1                                     # HA note below
    resources:
      requests: { cpu: 500m, memory: 2Gi }
      limits:   { cpu: "2",  memory: 4Gi }          # deliberate mem limit: bounded OOM > node starvation
    storageSpec:
      volumeClaimTemplate:
        spec:
          storageClassName: premium-rwo             # GKE PD-SSD (pd.csi.storage.gke.io / pd-ssd)
          accessModes: ["ReadWriteOnce"]
          resources: { requests: { storage: 50Gi } }
grafana:
  admin: { existingSecret: grafana-admin, userKey: user, passwordKey: password }  # from GCP Secret Manager
  sidecar:
    dashboards:  { enabled: true, label: grafana_dashboard, labelValue: "1", folderAnnotation: grafana_folder }
    datasources: { enabled: true, uid: ifed-telemetry, httpMethod: POST }   # renames built-in default's uid in place
  resources:
    requests: { cpu: 100m, memory: 128Mi }
    limits:   { cpu: 500m, memory: 512Mi }
kube-state-metrics:
  resources:
    requests: { cpu: 50m, memory: 64Mi }
    limits:   { cpu: 200m, memory: 256Mi }
```

**Target discovery — the release-label footgun (load-bearing).** By default `serviceMonitorSelectorNilUsesHelmValues: true`, so the chart template injects `serviceMonitorSelector: matchLabels {release: monitoring}` into the Prometheus CR, which the Operator then enforces during discovery [r0c1]. Consequence: an app ServiceMonitor is **silently ignored** unless it carries the label `release: monitoring`. `serviceMonitorNamespaceSelector: {}` (default) means **all namespaces**, so a Prometheus in ns `monitoring` discovers ServiceMonitors in ns `default` and `temporal`; a *nil* selector would mean Prometheus's own namespace only [r0c2]. Recommendation: keep the default label filtering (isolation-friendly, lets a second Prometheus coexist) and stamp `release: monitoring` on every Monitor, rather than setting `...NilUsesHelmValues: false`.

**Per-service ServiceMonitor.** Repo reality: each Service (driver/assigner/executor/meter) is ClusterIP on port 8000 with the port **already named `http`** — no port rename needed — but the Service has **no `metadata.labels`**, so a ServiceMonitor `spec.selector.matchLabels` matches nothing today. Two edits per service:
1. Add a `metadata.labels: {app: <name>}` block to `helm/templates/service.yaml` (it currently has only `metadata.name`).
2. New gated `helm/templates/servicemonitor.yaml`:
```yaml
{{- if .Values.metrics.enabled }}
apiVersion: monitoring.coreos.com/v1
kind: ServiceMonitor
metadata:
  name: {{ .Chart.Name }}
  labels: { release: {{ .Values.metrics.releaseLabel }} }   # MUST equal kube-prometheus-stack release ("monitoring")
spec:
  selector: { matchLabels: { app: {{ .Chart.Name }} } }     # matches the Service metadata label added above
  namespaceSelector: { matchNames: [default] }
  endpoints:
    - port: http                                            # existing named port on the 8000 Service
      path: /metrics
      interval: {{ .Values.metrics.interval | default "30s" }}
{{- end }}
```
`defaults.yaml` gains `metrics: { enabled: false, releaseLabel: monitoring, interval: 30s }`; flip `metrics.enabled: true` in each `{stgn,prod}/values.yaml`. Clone the template into assigner/executor/meter. **auth-apikey** (release `oauth-apikey`, port name `http`=4183) only if it actually serves `/metrics` (unverified — see §11). **agent-hive** has no Service → use a PodMonitor (same `release: monitoring` label) selecting pod label `app: agent-hive` on a named `containerPort` added per §2.5, gated behind `METRICS_PORT`.

**Grafana dashboard provisioning — sidecar ConfigMap (recommended).** The dashboard sidecar (`grafana-sc-dashboard`, kiwigrid/k8s-sidecar) auto-imports ConfigMaps carrying label `grafana_dashboard: "1"`; folder is set via the `grafana_folder` annotation, which requires `grafana.sidecar.dashboards.folderAnnotation: grafana_folder` (not a built-in default) [r0c3]. This keeps dashboard JSON as first-class repo files, symmetric with the local file-provider — the SAME `grafana/dashboards/*.json` is mounted locally and wrapped in a ConfigMap in-cluster. Place the ConfigMap in ns `monitoring` (sidecar default `searchNamespace: monitoring`; set `ALL` if elsewhere):
```yaml
apiVersion: v1
kind: ConfigMap
metadata:
  name: ifed-dashboards
  namespace: monitoring
  labels: { grafana_dashboard: "1" }        # EXACT label the sidecar watches
  annotations: { grafana_folder: "IFED" }
data:
  # upgrade.sh builds one key per grafana/dashboards/*.json (ifed-overview + the vendored Temporal dashboards)
  ifed-overview.json: |-
    { ...same JSON as grafana/dashboards/ifed-overview.json, panels bind datasource uid=ifed-telemetry... }
```

**Grafana datasource — pin the shared uid.** With Grafana + the chart's Prometheus, the in-cluster Prometheus is auto-provisioned as the DEFAULT datasource with uid `prometheus`, `isDefault: true`, `httpMethod: POST` [r0c4]. The uid is **not** hard-fixed — it is templated from `grafana.sidecar.datasources.uid` (a flat kube-prometheus-stack value, default `prometheus`). **Rename it in place to `ifed-telemetry`, keeping the built-in default enabled** (verified-correct path): you do NOT need `defaultDatasourceEnabled: false` + `additionalDataSources`, and there is no `sidecar.datasources.default.uid` key [r0c4, r0c5]. The `additionalDataSources` route (with `defaultDatasourceEnabled: false`) is only needed if the *default* must be a non-Prometheus datasource (e.g. Thanos). Locally, provision an identical datasource yaml with `uid: ifed-telemetry` but `url: http://prometheus:9090`; because Grafana binds panels by uid, the one dashboard renders in both. The Prometheus service DNS name (datasource URL) follows `fullnameOverride` → `http://monitoring-prometheus:9090`; confirm with `kubectl get svc -n monitoring` after first install (→ OQ-1). Editing datasources may not restart Grafana (the ConfigMap is not in the pod checksum) — `kubectl rollout restart deploy monitoring-grafana` after a change.

**Storage / retention sizing.** `premium-rwo` = PD-SSD (`pd.csi.storage.gke.io`, disk type pd-ssd); `standard-rwo` = pd-balanced (avoid `standard`/HDD) [r0c6]. Model: 50k active series × 30s over 30 d ≈ 144M samples/day × ~1.5 B ≈ ~10 GB (with compaction/WAL overhead) → `storage: 50Gi` leaves ~5× headroom; `retention: 30d`, `retentionSize: "40GB"` (~80% of the PVC — `retentionSize` counts only compacted blocks, not WAL/head/in-flight compaction, so it MUST be < the request) [r0c7, r0c8]; `walCompression: true` cuts WAL disk/RAM. Histogram-heavy Temporal timers (~73 buckets each) inflate effective series — budget generously. Default GKE reclaim policy is **DELETE** (uninstalling the chart drops the PD *and* history); if data must survive uninstall, create a `premium-rwo-retain` StorageClass (pd-ssd, `reclaimPolicy: Retain`, `allowVolumeExpansion: true`) and reference it. Because `premium-rwo` has `allowVolumeExpansion: true`, PVCs **can** be grown online later by patching each PVC's `spec.resources.requests.storage`; the only constraint is that the StatefulSet's `volumeClaimTemplates` field is immutable, so recreate the STS with `--cascade=orphan` only if you also want *future* replicas larger (grow-only, cannot shrink) [r0c6].

**Resources.** Prometheus head memory ~7.5–8 KiB/active-series (conservative; core structure ~3 KiB), CPU ~1 core/100k series [r0c7] → requests cpu 500m / mem 2Gi, limits cpu 2 / mem 4Gi (4Gi covers 50k series + histogram bucket expansion + Grafana query load). The memory *limit* is deliberate — a bounded OOM-kill is safer than unbounded growth starving the node. Grafana / kube-state-metrics / node-exporter / Operator run comfortably on chart defaults (optionally cap Grafana at 500m/512Mi). Validate post-deploy with `prometheus_tsdb_head_series` and `rate(process_cpu_seconds_total[5m])`.

**HA / replicas.** Prometheus is not clustered — "HA" means N replicas scraping the same targets, deduped at query time. For IFED (one shared dashboard, local-only retention, non-critical alerting) **1 replica is fine in both clusters**; accept a ~1–2 min metrics gap on pod restart / rolling STS update (RWO PVC means the new pod waits for the old to release the disk). For gap-free prod dashboards later: `prometheus.prometheusSpec.replicas: 2` + `podAntiAffinity: hard` and dedupe in Grafana (or add a Thanos sidecar+Querier). Note kube-prometheus-stack's default replica external label is **`prometheus_replica`** (not `replica`), so any Thanos dedup must use `--query.replica-label=prometheus_replica` [r0c9].

**Node placement.** No dedicated node pool is required at this scale — co-locate on the default pool. To isolate once Prometheus RAM grows: taint a small pool `dedicated=monitoring:NoSchedule`, then add matching `tolerations` + `nodeSelector: {cloud.google.com/gke-nodepool: monitoring}` to prometheus / grafana / alertmanager / operator / kube-state-metrics via their per-component `*.{nodeSelector,tolerations,affinity}` values — but do **not** nodeSelector-pin `prometheus-node-exporter` (it is a DaemonSet that must run on every node; only broaden its tolerations so it can also land on the tainted pool). For multi-replica Prometheus, spread with the chart's simplified `podAntiAffinity: hard`.

**Interval** — 30s default; drives series freshness and TSDB growth. The Temporal SDK `reportEvery` (§2.3) must be ≤ this.

---

## 6. Local docker-compose parity

Parity is now **tighter than under any managed backend**: local and prod run the *identical* software (Prometheus + Grafana), differing only in how Prometheus is configured (static `scrape_configs` locally vs Operator-managed ServiceMonitors in-cluster) and in the datasource URL. Add two services to `docker-compose.yaml` on the existing `local` bridge network:
```yaml
  prometheus:
    image: prom/prometheus
    networks: [local]
    volumes: [./monitoring/prometheus/prometheus.yml:/etc/prometheus/prometheus.yml:ro]
    ports: ["127.0.0.1:15090:9090"]
  grafana:
    image: grafana/grafana:11.4.0
    networks: [local]
    # No published port — reached via the api-gateway at /grafana (auth enforced there in stgn/prod), no Grafana login.
    environment:
      - GF_SERVER_ROOT_URL=http://localhost:15080/grafana/
      - GF_SERVER_SERVE_FROM_SUB_PATH=true
      - GF_AUTH_ANONYMOUS_ENABLED=true
      - GF_AUTH_ANONYMOUS_ORG_ROLE=Admin
      - GF_AUTH_DISABLE_LOGIN_FORM=true
    volumes:
      - ./grafana/provisioning:/etc/grafana/provisioning:ro
      - ./grafana/dashboards:/var/lib/grafana/dashboards:ro
```
`monitoring/prometheus/prometheus.yml` — static scrape (services resolve as `http://<service>:8000`):
```yaml
scrape_configs:
  - job_name: ifed
    scrape_interval: 30s
    metrics_path: /metrics
    static_configs:
      - targets: ["driver:8000","assigner:8000","executor:8000","meter:8000","agent-hive:8000"]
        labels: { }   # `service` comes from the app common tag, not here
  # temporal-server:<metrics-port> added when enabled
```
**The same** `grafana/dashboards/*.json` and a `grafana/provisioning/datasources/ifed.yaml` with `uid: ifed-telemetry`, `url: http://prometheus:9090` are mounted here. Because panels bind to the uid (not the URL), the identical dashboard renders locally and in prod. **Grafana access is routed through the api-gateway** (`api-gate/routing.yml` `grafana-route` → `grafana:3000`, `PathPrefix('/grafana')`, guarded by `auth-forward` in the same `IFED_AUTH_DISABLED` conditional as the other routes), so locally it opens password-free at `http://localhost:15080/grafana` and in stgn/prod it inherits the gateway's OAuth. Prometheus is published loopback-only at `localhost:15090` (Docker `1500X` convention).

---

## 7. Temporal server metrics

**Decision: keep the Temporal chart's BUNDLED prometheus/grafana subcharts DISABLED** (`prometheus.enabled: false`, `grafana.enabled: false`, already in `temporal/{stgn,prod}/values.yaml`), and scrape Temporal server's **native** Prometheus endpoint with a ServiceMonitor emitted by the *same* Temporal chart and discovered by *our* Operator. This is cleaner than the old GMP path — no hand-written CR, no `kubectl apply` — because the pinned chart (0.73.2) already ships `templates/server-service-monitor.yaml`.

Mechanism [research/web]:
- Each server role (frontend, internalFrontend, history, matching, worker) serves Prometheus `/metrics` on **port 9090**. The chart's per-role **headless** Service carries the named port `metrics` (targetPort `metrics`, appProtocol http); the non-headless frontend Service does NOT.
- `server.metrics.serviceMonitor.enabled: true` emits one ServiceMonitor per enabled role, selecting the headless Service (matchLabels include `app.kubernetes.io/headless: 'true'`) with endpoint port name `metrics`. This covers **matching** too (annotation-based scraping defaults `matching` off).

Values edit (`temporal/{stgn,prod}/values.yaml`):
```yaml
prometheus: { enabled: false }   # keep bundled subchart OFF
grafana:    { enabled: false }   # keep bundled subchart OFF
server:
  metrics:
    prometheus: { timerType: histogram }
    annotations: { enabled: false }             # ServiceMonitor path; avoid double-scrape via pod annotations
    serviceMonitor:
      enabled: true                             # chart emits one SM per role (fe/internal-fe/history/matching/worker)
      interval: 30s
      additionalLabels: { release: monitoring }  # MUST match our Prometheus serviceMonitorSelector
      metricRelabelings:                        # curate cardinality to what dashboards use (keep-list)
        - { sourceLabels: [__name__], regex: 'temporal_(request|request_latency|persistence_.*|task_.*|service_.*|shard_.*|history_.*|matching_.*|frontend_.*).*', action: keep }
```
**Ordering:** the `ServiceMonitor` CRD is installed by kube-prometheus-stack, so `monitoring` must deploy **before** `temporal/{env}/upgrade.sh` applies the ServiceMonitor CR (otherwise the chart apply fails). Prometheus `serviceMonitorNamespaceSelector: {}` already covers the temporal namespace.

This cleanly **resolves the earlier `docs/deploy/monitoring.md` contradiction**: that note (written for a bundled-Prometheus world) told operators to flip `prometheus.enabled: true`. Under a self-hosted Operator the bundled subchart is redundant and misleading — the correct action is to leave it OFF and use `server.metrics.serviceMonitor`. Update the doc (§10 Phase 3).

**Dashboards to provision** alongside `ifed-overview.json` — both community Temporal dashboards are now **vendored** and rebound to datasource uid `ifed-telemetry`, provisioned via the shared `ifed-dashboards` ConfigMap (prod, ns `monitoring`) + the file provider (local); panels bind by uid so the same JSON renders in both environments:
- `grafana/dashboards/temporal-server-general.json` — uid `temporal-server`, "Temporal Server Metrics" (github.com/temporalio/dashboards `server/server-general.json` == grafana.com ID **20528**); 23 panels, Prometheus refs rebound to uid `ifed-telemetry` (the `-- Grafana --` annotation datasource left intact). PromQL matches Temporal's native server metric names as-is.
- `grafana/dashboards/temporal-sdk-java-tally.json` — uid `temporal-sdk`, "Temporal Java/Go SDK (Tally) Metrics" (github.com/temporalio/dashboards `sdk/temporal-go-java-sdks-tally.json`; no grafana.com ID); 46 panels, Prometheus refs rebound to uid `ifed-telemetry` (`-- Grafana --`/`-- Mixed --` left intact, the `$datasource` picker var removed). **Caveat:** authored for the Java SDK's native tally→prometheus reporter naming; IFED exports client metrics via `MicrometerClientStatsReporter` (§2.3), so some metric names/units may still need fixing.
- Optional untested per-role dashboards under `misc/` (`frontend/history/matching/worker-service-specific.json`).

Vendored as JSON (rather than import-by-ID) to keep the shared-uid provisioning pattern and avoid Grafana needing outbound internet. Feeds §8 row 9.

---

## 8. Grafana dashboard layout

ONE dashboard, both domain and infra. Template variables:
- `$service` — `label_values(jvm_memory_used_bytes, service)`, multi-select.
- `$engine` — `label_values(ifed_execution_phase_duration_seconds, engine)`, multi-select.
- **No `$task_id`/`$agent_id`/`$workflow_id` variables** — those would require the forbidden high-cardinality labels (§4). Drill into a single task via Temporal UI / `ifed task view`, not the metrics dashboard.

| Row | Panels | Source |
|---|---|---|
| 1. Fleet SLO overview | `up` per service, global req rate, global 5xx ratio, p99 latency stat, `ifed_build_info` table | ktor_*, up |
| 2. HTTP RED (per service) | req rate by route, error ratio by status class, latency heatmap + p50/p95/p99, active requests | `ktor_http_server_requests_seconds`, `_active` |
| 3. Task lifecycle (domain) | workflow started/completed/failed by `workflow_type`, `ifed_execution_phase_duration_seconds` p95 by phase+engine, `ifed_iteration_submissions_aggregated`, `ifed_task_completed_total` by result | temporal_workflow_*, ifed_* |
| 4. Agent fleet (domain) | `ifed_assigner_waiting_agents`, `ifed_assigner_assignments_total` by result, `ifed_agent_task_duration_seconds` by phase, `ifed_agent_gpu_available` by device | ifed_* |
| 5. Errors & aborts (enum-mapped) | `ifed_agent_abort_reports_total` rate stacked by category and by phase, `ifed_agent_task_failures_total`, executor phase failures by result | ifed_*, temporal_activity_execution_failed_total |
| 6. Executor sandbox (USE) | `ifed_sandbox_workers_busy` vs total, `ifed_sandbox_worker_acquire_wait_seconds` p95, `ifed_artifact_transfer_seconds` by op+backend | ifed_* |
| 7. Temporal workers / SDK | `temporal_*_schedule_to_start_latency_seconds` p95 by task_queue, `temporal_worker_task_slots_available`, `temporal_activity_execution_latency_seconds` by activity_type, `temporal_workflow_task_execution_failed_total`, sticky-cache hit ratio, `temporal_*_request_failure_total` by operation | temporal_* |
| 8. JVM / runtime (USE) | heap/non-heap used vs max, `jvm_gc_pause_seconds` rate, live threads, process/system CPU, open FDs — by `$service` | jvm_*, process_* |
| 9. Temporal server (infra) | persistence latency, shard/task-queue lag, matching, frontend gRPC | Temporal server (§7) |
| 10. Gateway (Traefik) | request rate + 5xx ratio by router, p95 latency by entrypoint, requests by status code | `traefik_router_*`, `traefik_entrypoint_*` |

p95 query pattern (buckets present by default [corrected: c8]):
`histogram_quantile(0.95, sum by (le) (rate(temporal_activity_schedule_to_start_latency_seconds_bucket[5m])))`.

---

## 9. Traces-ready notes

Nothing here paints a corner for OpenTelemetry traces + log/trace correlation later:

1. **Micrometer Observation seam.** Keep domain call sites on the `MeterRegistry` interface (via `AppTelemetry.appRegistry`), never the concrete Prometheus type. Later, wrap in a `CompositeMeterRegistry` and `add()` an OTLP registry, plus a `micrometer-tracing-bridge-otel` + `ObservationRegistry`, without touching call sites. `PrometheusMeterRegistry` and an OTLP exporter coexist.
2. **Temporal trace context.** Metrics are set on the *stubs* only (`setMetricsScope`); `WorkerFactoryOptions`/`WorkflowClientOptions` are left untouched, so tracing drops in additively via `WorkerFactoryOptions.setWorkerInterceptors(...)` + a `WorkflowClientInterceptor` from the Temporal OpenTelemetry/OpenTracing module (artifact availability at 1.32.1 → OQ-7).
3. **HTTP trace context.** Add a Ktor OpenTelemetry plugin (coordinate → OQ-7) and **propagate trace headers in `DriverClient`/`AssignerClient`** — they don't propagate today, so future cross-service traces won't stitch without it. Decide a single HTTP instrumentation source (Micrometer plugin vs OTel auto-instrumentation) to avoid double-instrumentation.
4. **Log↔trace correlation.** The logstash `LogstashEncoder` JSON pipeline already carries a request-id via `CallId`. Add `trace_id`/`span_id` to the logback MDC alongside it once OTel is in — **do not remove `CallId` or the encoder**. Trace/span IDs go in the **MDC only, never as metric labels** (both a cardinality blow-up and a corner).
5. **Future traces backend = self-hosted Grafana Tempo.** The natural extension is an in-cluster **Tempo** fed by an **OTel Collector / Grafana Alloy** DaemonSet, provisioned as a Grafana datasource with a fixed uid (e.g. `ifed-traces`) via the SAME sidecar-ConfigMap (prod) / file-provider (local) pattern as §5–§6 — symmetric across both environments. Cloud Trace remains an optional alternative datasource. Because Grafana binds panels by datasource uid, wiring Tempo does not disturb the metrics dashboards, and metric↔trace exemplar links drop in via the shared uids.

---

## 10. Phased rollout — file-level checklist

### Phase 1 — deps + Temporal SDK + RED + local (MVP, one real dashboard)
- [ ] `settings.gradle.kts` — `include("common:telemetry")`.
- [ ] `gradle/libs.versions.toml` — add `micrometer=1.13.6`, `micrometerBom`, `micrometerCore`, `micrometerRegistryPrometheus`, `ktorServerMetricsMicrometer`.
- [ ] `buildSrc/src/main/kotlin/kotlin-jvm.gradle.kts` — add `platform("io.micrometer:micrometer-bom:1.13.6")` (mirror gRPC-BOM line).
- [ ] `common/telemetry/build.gradle.kts` + `common/telemetry/src/main/kotlin/AppTelemetry.kt` — two registries, `bindJvm()`, MeterFilters (self-scrape deny + Temporal bucket bounds).
- [ ] `common/server/build.gradle.kts` — add `common:telemetry` + `ktorServerMetricsMicrometer`.
- [ ] `common/server/src/main/kotlin/HttpServer.kt` — `telemetry: Boolean` param, `install(MicrometerMetrics){ registry=AppTelemetry.appRegistry; distinctNotRegisteredRoutes=false; meterBinders=emptyList() }`, `get("/metrics")`, CallLogging filter.
- [ ] `common/worker/build.gradle.kts` — add `common:telemetry`.
- [ ] `common/worker/src/main/kotlin/WorkerService.kt` — `.setMetricsScope(scope)` with `MicrometerClientStatsReporter(temporalRegistry)`, `reportEvery(com.uber.m3.util.Duration.ofSeconds(10))`; pass `telemetry = true` into `createServer`; single init seam `init { AppTelemetry.init(serviceName.lowercase()) }` (covers driver/assigner/executor).
- [ ] auth/apikey + agent/hive — `AppTelemetry.init(...)` inline (non-`WorkerService` services, per §2.4/§2.5).
- [ ] `docker-compose.yaml` + `monitoring/prometheus/prometheus.yml` — prometheus + grafana services.
- [ ] `grafana/provisioning/{datasources,dashboards}` + `grafana/dashboards/ifed-overview.json` — starter dashboard (RED + Temporal SDK + JVM rows), datasource `uid: ifed-telemetry`.

### Phase 2 — domain meters (still local)
- [ ] `executor/core/src/main/kotlin/ExecutionActivityImpl.kt` — `ifed_execution_phase_duration_seconds`, `ifed_iteration_submissions_aggregated`.
- [ ] `engine/sandbox/pool/src/main/kotlin/WorkerPool.kt` — sandbox gauges + acquire-wait timer + spawn counter.
- [ ] `artifactStorage/factory/src/main/kotlin/StorageFactory.kt` — metering decorator (`ifed_artifact_transfer_seconds`, `_bytes_total`).
- [ ] `assigner/core/src/main/kotlin/AssignerCore.kt` + `assigner/server/src/main/kotlin/AssignerService.kt` — `ifed_agent_abort_reports_total` (authoritative), `ifed_assigner_assignments_total`, `ifed_assigner_waiting_agents`, `ifed_longpoll_in_flight`.
- [ ] `agent/core/src/main/kotlin/AgentRuntime.kt` — `ifed_agent_task_failures_total`, `ifed_agent_task_result_total`, `ifed_agent_task_duration_seconds`.
- [ ] `auth/apikey/{build.gradle.kts,src/main/kotlin/Main.kt}` — inline MicrometerMetrics + `/metrics`.
- [ ] `agent/hive/{build.gradle.kts,src/main/kotlin/Start.kt}` — opt-in `METRICS_PORT` server + `ifed_agent_gpu_available`.
- [ ] Extend `ifed-overview.json` — domain/error/sandbox/artifact rows.
- [ ] (Optional) `driver/core/.../FederatedIterationWorkflowImpl.kt` — `ifed_iteration_phase_total` via `Workflow.getMetricsScope()` only.

### Phase 3 — prod self-hosted stack + per-service ServiceMonitors + Temporal server
- [x] `monitoring/{stgn,prod}/{values.yaml,upgrade.sh,uninstall.sh}` — kube-prometheus-stack **87.10.1** Helm release (ns `monitoring`, release `monitoring`), values per §5; `upgrade.sh` sources `script/common/upgrade.sh`, `helm repo add prometheus-community`, `sync_gcp_secret_json` for `grafana-admin`. **No `infra/` Terraform change** (Operator is in-cluster).
- [x] `{driver,assigner,executor,meter}/helm/templates/service.yaml` — add `metadata.labels: {app: <name>}`.
- [x] `{driver,assigner,executor,meter}/helm/templates/servicemonitor.yaml` + `defaults.yaml` `metrics:` block (`releaseLabel: monitoring`, port `http`, path `/metrics`, `namespaceSelector default`); flip `metrics.enabled: true` in each `{stgn,prod}/values.yaml`.
- [x] `agent/hive/helm/templates/{deployment.yaml,podmonitor.yaml}` — `IFED_TELEMETRY_PORT` env + named `containerPort` + PodMonitor (`release: monitoring`) on pod label `app: agent-hive`.
- [x] Grafana dashboard ConfigMap `ifed-dashboards` (`grafana_dashboard: "1"`, `grafana_folder: IFED`) wrapping all `grafana/dashboards/*.json` (ifed-overview + vendored Temporal dashboards) — applied by `monitoring/{env}/upgrade.sh`.
- [x] `temporal/{stgn,prod}/values.yaml` — `server.metrics.serviceMonitor.enabled: true` + `additionalLabels {release: monitoring}` + `prometheus.timerType: histogram`; keep bundled `prometheus.enabled`/`grafana.enabled` OFF. Ensure `monitoring` deploys **before** temporal (ServiceMonitor CRD ordering). Keys pending render-verify (OQ-2); keep-list deferred.
- [x] `grafana/dashboards/temporal-server-general.json` (20528) + `temporal-sdk-java-tally.json` — vendored, rebound to uid `ifed-telemetry`.
- [x] `api-gate/routing.yml` — explicit unconditional deny router for `/metrics` (loopback-only `ipAllowList` -> external `/metrics` gets 403; defense in depth, already unreachable since no PathPrefix matches).
- [x] `docs/deploy/monitoring.md`, `docs/dev/tech-debt.md` — replace "not yet wired"; correct the "flip `prometheus.enabled`" note to the ServiceMonitor approach (§7).
- [x] `api-gate` gateway metrics — Traefik `metrics.prometheus` on a dedicated internal `metrics` entrypoint (`:8082`, `addRoutersLabels: true`, buckets widened to 600s for the assigner long-poll tail); reuses the previously-dead `admin` containerPort as `metrics`; prod PodMonitor (`release: monitoring`, pod label `app: api-gate`, port `metrics`); local scrape job `api-gate:8082`; `TRAEFIK_API_DASHBOARD` disabled. NOT on the public `web:8000` entrypoint, so orthogonal to the `/metrics` deny router.

### Phase 4 — traces (later), self-hosted Tempo
- [ ] `common/telemetry` — wrap `appRegistry` in `CompositeMeterRegistry`; add OTLP registry + `micrometer-tracing-bridge-otel`.
- [ ] Temporal OTel worker/client interceptors (via `WorkerFactoryOptions`/`WorkflowClientOptions`).
- [ ] Ktor OTel plugin + `DriverClient`/`AssignerClient` trace-header propagation.
- [ ] logback — inject `trace_id`/`span_id` into MDC (keep `CallId` + LogstashEncoder).
- [ ] `monitoring/` (or a new `tracing/`) — in-cluster **Grafana Tempo** + **OTel Collector / Grafana Alloy**; Grafana Tempo datasource `uid: ifed-traces` via the sidecar/file provisioning pattern; Cloud Trace optional.

---

## 11. Open questions & risks

**Open questions (unverified — do not assert as fact until confirmed at implementation):**
- **OQ-1 — Prometheus service DNS + CRD-upgrade key.** With `fullnameOverride: monitoring`, the Grafana datasource URL is assumed `http://monitoring-prometheus:9090`; confirm the exact Service name with `kubectl get svc -n monitoring` after first install. Also confirm `crds.upgradeJob.enabled` exists in chart 87.10.1 (else manage CRD upgrades via `kubectl apply`).
- **OQ-2 — Temporal server ServiceMonitor keys.** Render the pinned temporal chart 0.73.2 to confirm `server.metrics.serviceMonitor.{enabled,additionalLabels,metricRelabelings}`, the native metrics port (9090, name `metrics`), and that it is independent of `prometheus.enabled`. Research indicates all of this holds; verify against the rendered chart before committing values. Local dev now exposes the same server metrics (`temporal/server/config_template.yaml` gated on `PROMETHEUS_ENDPOINT=0.0.0.0:9090`, tally framework + `timerType: histogram`) scraped as `temporal-server:9090` — so the vendored `temporal-server` dashboard (20528; un-prefixed `service_*`/`persistence_*` tally names, labels `temporal_service_type`/`temporal_namespace`) can be validated locally before prod. Panels only populate after workflow traffic flows.
- **OQ-3 — Shared vs dedicated registry.** This design uses a dedicated `temporalRegistry` per the c6 correction (tag-key `IllegalArgumentException` on a shared registry). Verify at wiring whether a single shared registry actually conflicts for `temporal_*`, or whether a tag-normalizing `MeterFilter` lets one registry serve everything (simpler `/metrics`).
- **OQ-4 — Ktor plugin install from the `routes` lambda.** For the agent/hive path, confirm `install(MicrometerMetrics){...}` is legal inside the `Application.()` receiver (the reused `createServer` param already gates it, so likely moot, but verify).
- **OQ-5 — `meterBinders = emptyList()` in Ktor 3.0.1** actually suppresses the plugin's default JVM binder registration (so `AppTelemetry.bindJvm()` is the sole source and the in-proc Simulator doesn't double-register).
- **OQ-6 — Micrometer binder exported names at 1.13.6** (`jvm_memory_used_bytes`, `jvm_gc_pause_seconds`, `process_cpu_usage`, …) match the dashboard PromQL. Low risk, well-established.
- **OQ-7 — Phase-4 OTel artifacts** exist and are compatible: Temporal OpenTelemetry interceptor at 1.32.1, `opentelemetry-ktor-3.0`, logback MDC trace instrumentation for logback 1.5.x, and the Tempo/OTel-Collector/Alloy chart choice.
- **OQ-8 — Scrapeability of the special targets.** Whether `auth-apikey` (port 4183, only `/ping` today) and `agent-hive` (no HTTP server today) actually serve a Prometheus `/metrics` endpoint is unverified — both need app-side work before their Monitors are enabled. Likewise the app `/metrics` endpoint, Micrometer wiring, and the local docker-compose Prometheus/Grafana are not in the repo yet (Phases 1–2 add them); this backend design assumes `/metrics` on the existing `http` port. The **api-gate** gateway is a distinct case — it emits Traefik's own Prometheus metrics on a dedicated internal `metrics` entrypoint (`:8082`), scraped pod-direct (PodMonitor) / `api-gate:8082` (local), separate from any app `http` port.

**Risks:**
- **Ktor 404 cardinality (high).** `distinctNotRegisteredRoutes` defaults to **true** → unmatched requests tag `route` with the raw path (unbounded; unauthenticated OOM DoS, ktorio/ktor#4722). Setting `distinctNotRegisteredRoutes=false` is **mandatory**, not optional [corrected: c2]. `address`/`throwable` are bounded — do not mistake them for the cardinality risk.
- **Workflow determinism (high).** Any Micrometer call inside `FederatedTaskWorkflowImpl`/`FederatedIterationWorkflowImpl` (including signal/query handlers, which run on the workflow thread) is a replayed side effect → double-count / non-determinism error. Emit lifecycle from Temporal SDK counters, activities, and HTTP handlers; if a counter must live in workflow code, use `Workflow.getMetricsScope()` (a replay-aware Tally scope, not a Micrometer meter) [confirmed/corrected c9]. Activity **retries** each fire the counter once per attempt — semantically correct, not a bug [c9].
- **Single-replica availability + in-cluster blind spot (high).** A 1-replica Prometheus loses ~1–2 min on restart/rolling update, and — more fundamentally — Prometheus dies with the very cluster it observes: a cluster or node-pool outage takes the whole observability stack down with it, exactly when you need it. Mitigations: put monitoring on a dedicated node pool; `remote_write` a curated subset to an external store (Grafana Cloud or a second-region Prometheus) so history/alerting survive; route at least the "cluster/target down" alert through an **external** alerting path (off-cluster Alertmanager or a Grafana Cloud alert) so a cluster-down event still pages.
- **Retention / storage sizing + PVC growth (medium).** An under-sized PVC makes Prometheus fill the disk and drop data; `retentionSize` (40GB) must stay < the request (50Gi) to leave WAL/compaction headroom. `premium-rwo` supports online expansion (patch the PVC) but the StatefulSet `volumeClaimTemplates` field is immutable; default reclaim policy DELETE loses history on uninstall (use `premium-rwo-retain`). Watch `prometheus_tsdb_storage_blocks_bytes` and node disk-free.
- **Prometheus RAM headroom vs active-series growth (medium).** Head memory scales ~7.5–8 KiB/series; a cardinality regression (one stray unbounded label) can OOM the pod. Keep the 4Gi limit, alert on `prometheus_tsdb_head_series` growth, and treat §4's forbidden-label discipline as the primary control.
- **Operator / CRD version management (medium).** Helm does **not** auto-upgrade the chart's CRDs on `helm upgrade`; a chart bump can silently run old CRDs. Use `crds.upgradeJob.enabled` (verify at 87.10.1) or `kubectl apply` the CRD manifests; CRDs persist after `helm uninstall` (delete manually).
- **ServiceMonitor release-label footgun (medium).** A ServiceMonitor/PodMonitor lacking `release: monitoring` is silently ignored — no error, the target just never appears in Prometheus. Every app + Temporal Monitor must carry it; renaming the Helm release breaks all of them at once.
- **Per-cluster duplication (medium/low).** `ifed-stgn` and `ifed-prod` each run their own full stack (Operator + Prometheus + Grafana + kube-state-metrics + node-exporter) — 2× cost and ops surface, and two Grafanas to keep in sync. Mitigated by the shared vendored `monitoring/{stgn,prod}` values and a single dashboard JSON, but drift is still possible.
- **Temporal reporter units (medium).** Latencies are exported in **seconds** (faithful nanosecond-precision source, no ms mismatch) — dashboards/buckets must use seconds [corrected: c8].
- **`reportEvery` staleness (low/medium).** Must be ≤ scrape interval (≤30s) or gauges lag and short-window `rate()` on counters distorts; uses `com.uber.m3.util.Duration`, not `java.time` [corrected: c10].
- **In-proc Simulator / tests (low, test-only).** No longer applicable as originally framed: the tool Simulator uses `createServer`'s `telemetry = false` default, so it neither serves `/metrics` nor inits `AppTelemetry` — the in-proc double-registration concern is moot for it (§2.2). Where multi-service one-JVM tests *do* construct the `*Service` classes, the guarded singleton still binds JVM binders exactly once and Ktor uses `meterBinders=emptyList()`, so no duplicate-registration warnings; registries are not reset between in-JVM Testcontainers runs (inert today — no test scrapes `/metrics` for a clean-slate assertion).
- **Long-poll latency skew (medium).** The assigner holds requests up to 600s; those land in `ktor_http_server_requests_seconds` and dominate max/avg. Exclude long-poll routes from RED SLO panels; use `ifed_longpoll_in_flight` for saturation.
- **`ktor_http_server_requests_active` drift on mid-long-poll disconnect (low/medium).** Ktor's plugin decrements the active-requests gauge only in the `ResponseSent` hook; a client that disconnects mid-hold (agent restart, network blip, client timeout < 600s) skips the decrement, so this gauge drifts upward over a long-running assigner's lifetime. Treat the Phase-2 `ifed_longpoll_in_flight` gauge as the authoritative long-poll saturation signal.
- **`temporal_*` latency histograms bounded to 600s (low).** The `MeterFilter` max-expected bound is 600s; any workflow/activity execution longer than that truncates into the `+Inf` bucket, so p95/p99 tails for the longest executions are understated — a documented Phase-1 tradeoff.
- **`/metrics` exposure (low).** Rides port 8000; the ServiceMonitor scrapes the ClusterIP Service on the `http` port **inside the cluster**. Externally unreachable because api-gate routes only declared PathPrefixes. The Phase-3 `metrics-deny` router adds defense in depth: `service: noop@internal` + a loopback-only `ipAllowList` (matched against RemoteAddr, so `X-Forwarded-For` cannot spoof it) → external `/metrics` gets 403 and no backend is ever reached. **Invariant:** this assumes RemoteAddr is never loopback for external traffic (true for GKE NEG/GFE and kube-proxy SNAT); if an in-pod proxy or service-mesh sidecar (Istio/Linkerd) ever fronts Traefik and delivers over `127.0.0.1`, switch to `ipStrategy.depth`/`excludedIPs`.
- **agent/hive new socket (low).** The opt-in metrics listener is new surface where none existed — confirm the sandbox isolation/seccomp profile and any NetworkPolicy permit binding the port, and that it doesn't disturb the `/tmp/agent-hive-engines-ready` readiness gate. Keep `METRICS_PORT` unset in local/dev/test.
