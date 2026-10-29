# Helm

[IFED](../../README.md) / [Docs](../README.md) / [Deploy](README.md) / Helm

Each service has its own Helm chart and per-environment scripts.

## Service catalog (staging)

| Service       | Deploy                           | Uninstall                          |
|---------------|----------------------------------|------------------------------------|
| Temporal      | `./temporal/stgn/upgrade.sh`     | `./temporal/stgn/uninstall.sh`     |
| Driver        | `./driver/stgn/upgrade.sh`       | `./driver/stgn/uninstall.sh`       |
| Assigner      | `./assigner/stgn/upgrade.sh`     | `./assigner/stgn/uninstall.sh`     |
| Executor      | `./executor/stgn/upgrade.sh`     | `./executor/stgn/uninstall.sh`     |
| API Gateway   | Deployment overlay              | Deployment overlay                 |
| OAuth Forward | `./auth/forward/stgn/upgrade.sh` | —                                  |
| OAuth Bearer  | `./auth/bearer/stgn/upgrade.sh`  | —                                  |
| OAuth API key | `./auth/apikey/stgn/upgrade.sh`  | `./auth/apikey/stgn/uninstall.sh`  |
| Agent Hive    | `./agent/hive/stgn/upgrade.sh`   | `./agent/hive/stgn/uninstall.sh`   |

Production is the same with `prod/` instead of `stgn/`. Note that prod uses [promote-from-staging](prod-promote.md) — never builds locally.

## Deploy a service (staging)

```bash
./<service>/stgn/upgrade.sh [image-tag]
```

The upgrade script:

1. Generates an image tag from the current git branch + commit (or uses the provided tag).
2. Builds and pushes the Docker image if not already in the registry.
3. Runs `helm upgrade` with atomic rollback on failure.
4. Shows pod status on success or debug info on failure.

Examples:

```bash
./driver/stgn/upgrade.sh                 # auto tag
./executor/stgn/upgrade.sh my-tag        # explicit tag
```

## Uninstall

```bash
./<service>/stgn/uninstall.sh
```

Removes the Helm release and any associated resources (Temporal secrets, etc.).

## Rollback

```bash
helm history <service-name>
helm rollback <service-name> <revision> --wait --timeout 5m
```

## Environment variables

`stgn/values.yaml` and `prod/values.yaml` per service hold environment-specific config (replicas, resources, env vars). Modify these files; keep stgn and prod in sync unless divergence is intentional.

## Deployment order (fresh cluster)

For staging or prod (substitute `prod` accordingly):

1. Infrastructure (`./infra/stgn/apply.sh`).
2. Temporal (`./temporal/stgn/upgrade.sh`).
3. Core services in parallel: Driver, Assigner, Executor.
4. Auth services in parallel: OAuth Forward, Bearer, API key.
5. API Gateway (use the deployment overlay or supply routing values to `api-gate/helm`).
6. Agent Hive (optional, `./agent/hive/stgn/upgrade.sh`).
7. Disruption budgets (`./infra/disruption-budgets/apply.sh stgn`) after essential services have at least two ready replicas; see [capacity operations](operations.md#gke-capacity-and-disruption-safety).

For **prod**, managed SSL certificates stay in `PROVISIONING` until `ifed.jbf.app` resolves to the load balancer IP printed by `terraform output load_balancer`. Register that A record before expecting HTTPS to work.

## See also

- [Kubernetes](kubernetes.md) — preflight, namespaces.
- [Prod promote](prod-promote.md) — production deploy model.
- [Terraform](infra-terraform.md) — cluster bring-up.
