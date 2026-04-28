# Infrastructure (Terraform)

[IFED](../../README.md) / [Docs](../README.md) / [Deploy](README.md) / Terraform

Infrastructure is managed via Terraform in [`infra/`](../../infra/).

## Layout

```text
infra/
├── modules/        # Reusable Terraform modules
├── stgn/           # Staging
└── prod/           # Production
```

## Initialize

```bash
./infra/stgn/init.sh    # or prod
```

## Apply

```bash
./infra/stgn/apply.sh   # or prod
```

## Scope

Terraform manages the **infrastructure shell** (GCP service accounts, secrets, networking, GKE cluster) but **not secret values**. Sensitive data is set once via `gcloud` and persists across Terraform applies.

## OAuth credentials (one-time, or rotation)

```bash
# Staging
echo '{"client_id":"<id>","client_secret":"<secret>","allowed_email_domain":"jetbrains.com","cookie_secret":"<cookie-secret>"}' | \
  gcloud secrets versions add ifed-stgn-oauth-credentials --data-file=- --project=jetbrains-fed-compute

# Production
echo '{"client_id":"<id>","client_secret":"<secret>","allowed_email_domain":"jetbrains.com","cookie_secret":"<cookie-secret>"}' | \
  gcloud secrets versions add ifed-prod-oauth-credentials --data-file=- --project=jetbrains-fed-compute
```

After setting the secret, sync to Kubernetes by redeploying `auth/forward`:

```bash
./auth/forward/stgn/upgrade.sh   # or prod
```

## Variables

`infra/stgn/config.tfvars` and `infra/prod/config.tfvars` hold non-sensitive variables. Sensitive values (OAuth credentials, DB passwords) are managed via `gcloud secrets`.

## DNS for prod HTTPS

After `terraform apply`, register an A record for `ifed.jbf.app` pointing at the load balancer IP printed by `terraform output load_balancer`. Managed SSL certificates remain `PROVISIONING` until DNS resolves.

## See also

- [Kubernetes](kubernetes.md) — connecting to the cluster Terraform created.
- [Helm](helm.md) — deploying services on top.
- [Auth](../dev/auth.md) — what consumes the OAuth credentials secret.
