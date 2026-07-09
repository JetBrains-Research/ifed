# Ports

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Ports

## Port plan

| Service          | Docker  | Local dev (host) | Notes                                |
|------------------|---------|------------------|--------------------------------------|
| Temporal gRPC    | 50000   | 55000            | TLS                                  |
| Temporal HTTP    | 50001   | 55001            |                                      |
| Artifact storage | 50003   | 55003            |                                      |
| Driver           | 50004   | 55004            |                                      |
| Assigner         | 50005   | 55005            |                                      |
| Executor         | 50006   | 55006            |                                      |
| Temporal UI      | 50007   | 55007            | HTTPS, self-signed cert in dev       |
| API gateway      | 50080   | —                | HTTP entry to `/temporal`/`/driver`/`/assigner` |
| Prometheus       | 15090   | —                | loopback-bound; local-dev only       |
| Grafana          | 15080/grafana | —          | via api-gate `/grafana`; auth at gateway |

Every service container exposes `8000` internally (via `PORT` env var).

## Conventions

1. Services in Docker MUST expose port `8000` (and others sequentially: `8001`, `8002`, …).
2. Docker host-port mapping: `8000 → 5000X` where X is the service index.
3. Services running locally MUST listen on `5500X` (X matches the docker-side index).

This pattern keeps `5000X` as docker, `5500X` as local-dev, no overlap.

## See also

- [Architecture](architecture.md) — service topology.
- [Deploy: docker-compose](../deploy/docker-compose.md) — exposed ports per service.
- [Module conventions](module-conventions.md) — port env-var convention.
