# Operations

[IFED](../../README.md) / [Docs](../README.md) / [Deploy](README.md) / Operations

Recurring operational tasks for IFED clusters. Mostly DB access and on-call recipes.

## Connect to Temporal DB

### Staging

```bash
cloud-sql-proxy --port=15432 jetbrains-fed-compute:europe-west4:stgn-temporal &
PGPASSWORD=$(gcloud secrets versions access latest --secret=ifed-stgn-temporal-postgres-password --project=jetbrains-fed-compute) \
  psql -h 127.0.0.1 -p 15432 -U postgres
```

### Production

```bash
cloud-sql-proxy --port=15432 jetbrains-fed-compute:europe-west4:prod-temporal &
PGPASSWORD=$(gcloud secrets versions access latest --secret=ifed-prod-temporal-postgres-password --project=jetbrains-fed-compute) \
  psql -h 127.0.0.1 -p 15432 -U postgres
```

## Rotate OAuth credentials

See [Terraform: OAuth credentials](infra-terraform.md#oauth-credentials-one-time-or-rotation).

## Rollback a service

```bash
helm history <service-name>
helm rollback <service-name> <revision> --wait --timeout 5m
```

See [Helm: rollback](helm.md#rollback).

## Tail logs

```bash
kubectl logs -f deployment/<service-name>
```

For agent-side task logs, see the [`ifed task logs` reference](../cli/task.md#task-logs).

## Inspect Temporal workflows

[Temporal UI](https://stgn.ifed.jbf.app/temporal) (auth required). For low-level access:

```bash
tctl --address localhost:7233 workflow list
tctl --address localhost:7233 workflow show -w <workflow-id>
```

## See also

- [Helm](helm.md) — deploy / uninstall / rollback.
- [Monitoring](monitoring.md) — dashboards and alerts.
- [Log pipeline](../dev/log-pipeline.md) — agent log forwarding.
