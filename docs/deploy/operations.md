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

## Temporal SQL audit policy

The instance default is `pgaudit.log=all`. Temporal's application IAM roles use `write,ddl,role`, retaining data changes, schema changes and privilege changes. Administrator connections retain full auditing. The PostgreSQL Terraform grants job applies the role policy; changing `iam_user_audit_log` triggers a new execution.

Role settings take effect on new connections. After a policy change, restart Temporal server deployments one at a time using the explicit staging or production context. Wait for each rollout and verify `temporal operator cluster health` returns `SERVING` from `temporal-admintools`. Avoid terminating database sessions or restarting the SQL instance.

Verify the application policy with a new IAM-authenticated connection through the existing automatic-IAM proxy:

```bash
CLOUDSDK_CORE_ACCOUNT=iurii.akatov@jetbrains.com \
kubectl --context=gke_jetbrains-fed-compute_europe-west4-a_ifed-stgn \
  -n default exec deployment/temporal-admintools -- \
  psql -X -h 127.0.0.1 -U ifed-stgn-temporal@jetbrains-fed-compute.iam \
  -d temporal -c 'SHOW pgaudit.log;'
```

For production, replace both `stgn` occurrences with `prod`. Verify both Temporal databases have pgAudit enabled. Use a rolled-back temporary table to check that application INSERT, DDL and GRANT operations still generate audit entries, application SELECT probes do not, and administrator SELECT probes do. Check the recorded audit class rather than relying only on statement text.

To restore the original full policy immediately, connect as `postgres` through the authenticated proxy and reset the affected role:

```sql
ALTER ROLE "ifed-stgn-temporal@jetbrains-fed-compute.iam" RESET pgaudit.log;
-- Use the production role on the production instance.
```

Set `iam_user_audit_log = ["all"]` in `infra/main.tf` and apply the targeted grants job in each affected environment to persist the rollback. Refresh connections through sequential rolling restarts again. Keep the instance flags and project Cloud SQL audit configuration enabled throughout.

## Rotate OAuth credentials

See [Terraform: OAuth credentials](infra-terraform.md#oauth-credentials-one-time-or-rotation).

## GKE capacity and disruption safety

Node-pool bounds live in `infra/{stgn,prod}/config.tfvars` under `kube_autoscaling`: staging uses `3–8` and production `3–6`. `kube_node_count` seeds new pools; Terraform ignores subsequent node-count changes so it does not undo autoscaler decisions. The [cost optimization acceptance checks](cost-optimization.md#concurrent-capacity-acceptance) record the five- and ten-task measurements. Node auto-provisioning remains disabled independently of pool autoscaling.

For subsequent reductions, benchmark finite batches of five and ten concurrent example tasks before and after the change. Measure node and container CPU/memory, pending pods, new restarts/OOMs, executor queue and phase elapsed time, and full task completion time. Include worker startup in the report and compare executor performance after startup separately. Federation waiting can vary with the shared agent workers; node autoscaling does not add workflow execution slots. A fixed 48-hour soak is not required for the current workload target. Review and apply a saved Terraform plan that updates the existing pool in place, then watch each eviction and workload recovery and verify the settled node count.

After the core services and both agent hives are ready, install the separate disruption-budget release:

```bash
CLOUDSDK_CORE_ACCOUNT=iurii.akatov@jetbrains.com infra/disruption-budgets/apply.sh stgn
CLOUDSDK_CORE_ACCOUNT=iurii.akatov@jetbrains.com infra/disruption-budgets/apply.sh prod
```

The release permits one unavailable replica for each essential service and the hive. Keep at least two ready replicas per controller. Hive placement requires separate hostnames in staging and production. Its `OnDelete` strategy applies the new placement rule when a pod is recreated; changing the template alone does not restart running hives. Direct pod deletion and the hive's bulk deployment procedure bypass PodDisruptionBudgets, so use eviction-based drains for capacity validation.

Check readiness, disruption allowances, pending pods and Temporal health with the explicit environment context:

```bash
export CLOUDSDK_CORE_ACCOUNT=iurii.akatov@jetbrains.com
context=gke_jetbrains-fed-compute_europe-west4-a_ifed-stgn
kubectl --context="$context" get nodes,pdb,deploy,statefulset
kubectl --context="$context" get pods -A --field-selector=status.phase=Pending
kubectl --context="$context" exec deployment/temporal-admintools -- temporal operator cluster health
```

For a controlled drain, inspect the node's workloads and storage first, run representative tasks, then use `kubectl drain --ignore-daemonsets --timeout=8m`. Add `--delete-emptydir-data` only after confirming those volumes contain disposable data. Never disable eviction or bypass a budget. Uncordon the node after the test if it still exists. Check that an in-progress aggregation completes during the executor's 120-second activity drain. Keep its pod termination allowance at 150 seconds. Workers keep heartbeat reporting and their Temporal connection alive until active activities finish, then shut down the SDK and close engine/storage resources. New workflows use a 30-second heartbeat timeout, with the initial retry two seconds later; already scheduled legacy activities keep their recorded timeout.

Promote the heartbeat-capable executor image before the driver image that schedules shorter timeouts. For a rollback, restore the driver first and retain heartbeat-capable executors until workflows using the shorter timeout have ended. Restoring executors without heartbeats while those workflows remain active can time out healthy work. Review the [recorded recovery tests](cost-optimization.md) and use the same image digests tested in staging.

To restore staging capacity, set both autoscaling bounds to `8` and apply the existing node pool. Raising the minimum alone does not guarantee immediate growth: [GKE can wait for unschedulable pods](https://docs.cloud.google.com/kubernetes-engine/docs/concepts/cluster-autoscaler#how_gke_handles_boundary_size_constraints). For immediate recovery after fixing the bounds, explicitly grow the pool to eight:

```bash
gcloud container clusters resize ifed-stgn --node-pool=default-pool --num-nodes=8 \
  --zone=europe-west4-a --project=jetbrains-fed-compute \
  --account=iurii.akatov@jetbrains.com --quiet
```

For production rollback, set bounds to `6–6` and use six nodes and the production cluster in the resize command. Keep the safety release and extra replicas while capacity recovers. Fix the bounds before emergency growth so autoscaling does not undo it. Restore capacity if new OOMs, persistent scheduling failures or an executor phase p95 regression above 10% persists after worker startup. Track federation waiting and total-task latency separately, and investigate their recorded tail variation if tighter completion times are required. Boot-disk type changes require a separate replacement-pool migration; this rollout retains existing SSD disks.

## Retired Cloud Run backend

`jbr-fed-backend` is the retired legacy computation API. On 12 October 2026, both service and revision minimum-instance settings were set to zero, preserving the deployed image and instance-based CPU billing. The service remains available on demand. Its former asynchronous computations used in-memory state and local files, so restore capacity or implement durable execution before reintroducing computation clients. The active `fedback` service is separate.

The owning Terraform configuration is `terraform/main.tf` in the sibling `jetbrains-federated` checkout. It must retain both minima at zero and `cpu_idle = false`. Deployment used the Cloud Run API because the selected account cannot read the `jbr-fed-terraform` state bucket.

To restore always-running capacity:

```bash
gcloud run services update jbr-fed-backend \
  --project=jetbrains-fed-compute --region=europe-west4 \
  --account=iurii.akatov@jetbrains.com \
  --min=1 --min-instances=1
```

Set both `min_instance_count` values back to one in the owning Terraform source as well. Verify revision readiness and authenticated `/v1/health:alive` and `/v1/health:ready` responses. After a scale-to-zero change, stop sending probes and check `run.googleapis.com/container/instance_count` and `run.googleapis.com/container/billable_instance_time`; Cloud Run can retain idle instances temporarily, so the configuration change does not immediately prove zero running instances.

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
