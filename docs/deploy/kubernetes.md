# Kubernetes

[IFED](../../README.md) / [Docs](../README.md) / [Deploy](README.md) / Kubernetes

Pre-flight setup for working with the staging or production clusters.

## Prerequisites

1. Install and configure the gcloud CLI:

   ```bash
   gcloud config set account <your-login>@jetbrains.com
   gcloud auth login
   gcloud auth application-default login
   gcloud auth application-default set-quota-project jetbrains-fed-compute
   ```

2. Configure kubectl to connect to the target cluster:

   ```bash
   # Staging
   gcloud container clusters get-credentials ifed-stgn --zone europe-west4-a --project jetbrains-fed-compute
   # Production
   gcloud container clusters get-credentials ifed-prod --zone europe-west4-a --project jetbrains-fed-compute
   ```

3. Ensure Helm is installed.

## Environments

| Env  | Cluster     | Domain              | Terraform     | Helm dir     |
|------|-------------|---------------------|---------------|--------------|
| stgn | `ifed-stgn` | `stgn.ifed.jbf.app` | `infra/stgn/` | `*/stgn/`    |
| prod | `ifed-prod` | `ifed.jbf.app`      | `infra/prod/` | `*/prod/`    |

## Namespace

By default, services deploy to the `default` namespace. Override:

```bash
NAMESPACE=staging ./driver/stgn/upgrade.sh
```

## Preflight check (prod)

Every prod-targeted `upgrade.sh` / `uninstall.sh` runs a preflight that refuses to proceed unless the current kubectl context refers to the `ifed-prod` cluster. To bypass in an emergency:

```bash
IFED_PROD_SKIP_PREFLIGHT=1 ./driver/prod/upgrade.sh
```

(Noisy warning. Use sparingly.)

## See also

- [Helm](helm.md) — per-service deploy/uninstall scripts.
- [Prod promote](prod-promote.md) — production deploy model.
- [Terraform](infra-terraform.md) — cluster shell.
