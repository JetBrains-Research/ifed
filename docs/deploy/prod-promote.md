# Prod promote

[IFED](../../README.md) / [Docs](../README.md) / [Deploy](README.md) / Prod promote

Production deploys are **promotions from staging** — the prod scripts never build a container image. They read an image tag, verify it exists in the artifact registry, and `helm upgrade` prod to that tag.

## How `*/prod/upgrade.sh` works

Two modes:

- **Auto-discover (no arg)** — the script queries the staging cluster (via a tempfile `KUBECONFIG`, so your prod context is not disturbed) and promotes whatever image is currently running in stgn for that service.
- **Explicit tag** — `./driver/prod/upgrade.sh main-a1b2c3d4`. Use when you need to pin a specific build.

If the requested image isn't in the registry, the script aborts before touching prod — deploy to stgn first.

## Preflight check

Prod scripts refuse to proceed unless the current kubectl context is `ifed-prod`. To bypass in an emergency:

```bash
IFED_PROD_SKIP_PREFLIGHT=1 ./driver/prod/upgrade.sh
```

Noisy warning. Use sparingly.

## Agent Hive native deps

`agent/hive/prod/upgrade.sh` promotes the PyTorch native-deps bundle the same way:

```bash
gsutil -m rsync -r gs://ifed-stgn-deps/ gs://ifed-prod-deps/
```

No local rebuild. Both this script and `tool/deploy.sh stable` call the shared `script/common/promote-deps.sh` (single source of the `stgn -> prod` bucket pair), so the CLI publish promotes staging deps the same way instead of rebuilding the bridge in Docker.

If a specific artifact is still missing from one store after promotion, the deps deploy self-heals by copying it across (HTTP ↔ GCS) rather than rebuilding — see `engine/pytorch/agent/deploy.sh`.

## Why no local build for prod

- Reproducibility: the artifact deployed to prod is bit-for-bit identical to what was tested on stgn.
- Auditability: every prod deploy traces back to a stgn deploy with a known image tag.
- Speed: no build step to run on the operator's machine.

## See also

- [Helm](helm.md) — per-service `*/stgn/upgrade.sh` workflow.
- [Kubernetes](kubernetes.md) — kubectl context setup.
- [Terraform](infra-terraform.md) — managed-cert and DNS prerequisites for prod HTTPS.
