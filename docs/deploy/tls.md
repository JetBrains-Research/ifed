# TLS / SSL

[IFED](../../README.md) / [Docs](../README.md) / [Deploy](README.md) / TLS

All services communicate with Temporal using TLS.

## Architecture

- **Direct TLS on temporal-server** — TLS is configured via the Temporal config template.
- **Self-signed certificates** for development.
- **TLS for all external connections**: workers → Temporal, Temporal UI, API access.

## Certificate locations

| File                          | Purpose                          |
|-------------------------------|----------------------------------|
| `temporal/certs/ca.cert`      | Certificate authority.           |
| `temporal/certs/cluster.pem`  | Server certificate.              |
| `temporal/certs/cluster.key`  | Server key.                      |
| `temporal/certs/client.pem`   | Client certificate.              |
| `temporal/certs/client.key`   | Client key.                      |

## Generate self-signed certs (dev)

```bash
cd temporal && ./generate_certs.sh
```

Required before first run of any service that talks to Temporal.
The generated files are ignored by Git. The script keeps an existing complete set and refuses to overwrite a partial set.

## Production

The generated `temporal/certs/` files are for local development and tests. Kubernetes deployments use certificates supplied through their own TLS configuration; do not copy local development keys into a cluster.

Staging and production use cert-manager with Google Certificate Authority Service. The Temporal deployment scripts install Reloader in the application namespace and wait for both certificates to be ready before updating Temporal:

```bash
./temporal/stgn/upgrade.sh   # or prod
```

Reloader watches the `temporal-server-tls` and `temporal-client-tls` secrets through the workloads' reload annotations. Certificate renewal triggers a rolling restart so processes load the renewed certificate.

If Temporal serves an expired certificate while cert-manager reports a valid replacement, restart its certificate consumers and verify a fresh connection:

```bash
task_context=gke_jetbrains-fed-compute_europe-west4-a_ifed-prod
kubectl --context="$task_context" -n default rollout restart deployment -l app.kubernetes.io/instance=temporal
kubectl --context="$task_context" -n default rollout status deployment -l app.kubernetes.io/instance=temporal --timeout=10m
kubectl --context="$task_context" -n default exec deploy/temporal-admintools -c admin-tools -- temporal operator namespace describe --namespace default
```

Check that the `reloader` Helm release is deployed in `default`; pod readiness alone does not prove that Temporal is serving the current certificate.

## Ports

See [ports](../dev/ports.md). TLS-relevant entries:

| Port  | Service             |
|-------|---------------------|
| 15000 | Temporal gRPC (TLS) |
| 15001 | Temporal HTTP API   |
| 15080 | API Gateway (Traefik) — HTTP entry to `/temporal/`, `/driver/`, `/assigner/` |

## See also

- [docker-compose](docker-compose.md) — local stack.
- [Helm](helm.md) — production deployment.
- [Auth](../dev/auth.md) — OAuth on top of TLS.
