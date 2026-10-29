# Deployment

[IFED](../../README.md) / [Docs](../README.md) / Deploy

IFED ships through three deployment surfaces: local Docker for development, Kubernetes (via Helm) for staging and production, Terraform for the cluster shell.

## Pages

- [docker-compose](docker-compose.md) — local stack via `docker-compose up`.
- [TLS](tls.md) — generating certificates, Temporal TLS configuration.
- [Kubernetes](kubernetes.md) — gcloud / kubectl prerequisites, environments, namespaces.
- [Helm](helm.md) — per-service deploy/uninstall scripts, rollback.
- [Prod promote](prod-promote.md) — promote-from-staging deploy model.
- [CI/CD](ci-cd.md) — GitHub Actions pipeline, affected detection, version gate.
- [Terraform](infra-terraform.md) — `infra/` layout, OAuth credentials, init/apply.
- [Tool releases](tool-channel.md) — versioned CLI archives on GitHub Releases.
- [Operations](operations.md) — cloud-sql-proxy and recurring tasks.
- [Cost optimization](cost-optimization.md) — October comparison, staged savings plan, and rollout status.
- [Monitoring](monitoring.md) — service logs, metrics, dashboards.

## Environments

| Env  | Cluster     | Domain              | Terraform     | Helm dir     |
|------|-------------|---------------------|---------------|--------------|
| stgn | `ifed-stgn` | `stgn.ifed.jbf.app` | `infra/stgn/` | `*/stgn/`    |
| prod | `ifed-prod` | `ifed.jbf.app`      | `infra/prod/` | `*/prod/`    |

Production deploys promote from staging — see [prod-promote](prod-promote.md).

## See also

- [Architecture](../dev/architecture.md) — service topology.
- [Auth](../dev/auth.md) — OAuth wiring across environments.
- [Ports](../dev/ports.md) — port plan.
