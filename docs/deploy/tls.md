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

## Ports

See [ports](../dev/ports.md). TLS-relevant entries:

| Port  | Service             |
|-------|---------------------|
| 15000 | Temporal gRPC (TLS) |
| 15001 | Temporal HTTP API   |
| 15080 | API Gateway (Traefik) — HTTP entry to `/temporal/`, `/driver/`, `/assigner/` |

## See also

- [docker-compose](docker-compose.md) — local stack.
- [Auth](../dev/auth.md) — OAuth on top of TLS.
