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

## Production

Replace the self-signed certificates in `temporal/certs/` with certificates from a trusted CA, then redeploy `temporal/`:

```bash
./temporal/stgn/upgrade.sh   # or prod
```

## Ports

See [ports](../dev/ports.md). TLS-relevant entries:

| Port  | Service             |
|-------|---------------------|
| 50000 | Temporal gRPC (TLS) |
| 50001 | Temporal HTTP API   |
| 50080 | API Gateway (Traefik) — HTTP entry to `/temporal/`, `/driver/`, `/assigner/` |

## See also

- [docker-compose](docker-compose.md) — local stack.
- [Helm](helm.md) — production deployment.
- [Auth](../dev/auth.md) — OAuth on top of TLS.
