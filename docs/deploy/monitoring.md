# Monitoring

[IFED](../../README.md) / [Docs](../README.md) / [Deploy](README.md) / Monitoring

## Service logs

Service stdout flows into GCP Cloud Logging via the standard GKE logging agent.

Staging combined view: [https://cloudlogging.app.goo.gl/3yDX9AhbQQpWXDPG8](https://cloudlogging.app.goo.gl/3yDX9AhbQQpWXDPG8)

## Agent task logs

Agents that run with `--share-log` forward their task-scoped logs to the assigner, which re-emits them as JSON on its `agent.logs` logger. They land in Cloud Logging with payload key `jsonPayload.logger_name="agent.logs"`.

Query:

```text
jsonPayload.logger_name="agent.logs" AND jsonPayload.taskId="<task-id>"
```

The CLI wraps this:

```bash
ifed task logs <task-id>
```

See [log pipeline](../dev/log-pipeline.md).

## Metrics

Metrics are wired end to end (design: [telemetry-design.md](../dev/telemetry-design.md)). Services expose Micrometer `/metrics` on port 8000 (the api-gate gateway is the exception — Traefik metrics on a dedicated internal `:8082` entrypoint); the same Prometheus + Grafana software runs both locally and in-cluster, with one shared dashboard bound to datasource uid `ifed-telemetry`.

- **Local** (Phase 1): `docker-compose up` starts Prometheus + Grafana with a static scrape config (`monitoring/prometheus/prometheus.yml`) and file-provisioned datasource/dashboards (`grafana/`). The scrape covers the apps (`:8000`), the api-gate gateway (Traefik, `:8082`), and the Temporal server (tally metrics on `:9090`, enabled via `PROMETHEUS_ENDPOINT` in `temporal/server/config.docker.env`), so all three dashboards populate locally.
- **Prod / stgn** (Phase 3): a self-hosted kube-prometheus-stack (Prometheus Operator + Prometheus + Grafana + kube-state-metrics + node-exporter) deployed via `monitoring/{stgn,prod}/upgrade.sh` (release `monitoring`, namespace `monitoring`). Per-service `ServiceMonitor`s (driver/assigner/executor/meter), `PodMonitor`s for agent-hive and the api-gate gateway (Traefik metrics), and the Temporal server `ServiceMonitor` feed it; every Monitor carries `release: monitoring` and app Monitors live in namespace `default`.

Deploy `monitoring/` **before** `temporal/` so the `ServiceMonitor` CRD exists when the Temporal chart emits its server Monitor. Do NOT flip the Temporal chart's bundled `prometheus.enabled`/`grafana.enabled` — they stay OFF; Temporal's native `/metrics` is scraped via `server.metrics.serviceMonitor` instead.

## Traces

Tracked in [tech debt](../dev/tech-debt.md) — deferred (Phase 4: self-hosted Grafana Tempo).

## Temporal visibility

Open question — see [Temporal visibility](https://docs.temporal.io/self-hosted-guide/visibility) and the [tech-debt entry](../dev/tech-debt.md). Currently we rely on the Temporal UI for inspection.

## See also

- [Operations](operations.md) — DB access, log tailing.
- [Log pipeline](../dev/log-pipeline.md) — internals of `--share-log`.
- [`ifed task logs`](../cli/task.md#task-logs) — CLI wrapper.
