# Ports

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Ports

## Port plan

| Service          | Docker  | Local dev (host) | Notes                                |
|------------------|---------|------------------|--------------------------------------|
| Temporal gRPC    | 15000         | 55000            | TLS                                        |
| Temporal HTTP    | 15001         | 55001            |                                            |
| Artifact storage | 15003         | 55003            |                                            |
| Driver           | 15004         | 55004            |                                            |
| Assigner         | 15005         | 55005            |                                            |
| Executor         | 15006         | 55006            |                                            |
| Meter            | 15007         | 55008            | training-metrics reporter (Trackio/stdout); 55007 taken by Temporal UI |
| Temporal UI      | 15080/temporal| 55007            | via api-gate `/temporal`; HTTPS self-signed in dev |
| API gateway      | 15080         | —                | HTTP entry: `/temporal` `/driver` `/assigner` `/executor` `/grafana` |
| Prometheus       | 15090         | —                | loopback-bound; local-dev only             |
| Grafana          | 15080/grafana | —                | via api-gate `/grafana`; auth at gateway   |

Every service container exposes `8000` internally (via `PORT` env var).

## Conventions

1. Services in Docker MUST expose port `8000` internally (via the `PORT` env var).
2. Docker host-port mapping: `8000 → 1500X`, where X is the service index (driver 4, assigner 5, executor 6, meter 7, …).
3. Services running locally (outside Docker) MUST listen on `5500X` (X matches the docker-side index); a collision bumps to the next free (Meter is 55008 because Temporal UI holds 55007).
4. Edge/aux services deviate from the index scheme: the api-gateway is `15080` and Prometheus `15090`; the Temporal UI and Grafana have no direct host port and are reached through the gateway at `/temporal` and `/grafana`.

This pattern keeps `1500X` as docker host ports and `5500X` as local-dev, with no overlap.

## See also

- [Architecture](architecture.md) — service topology.
- [Deploy: docker-compose](../deploy/docker-compose.md) — exposed ports per service.
- [Module conventions](module-conventions.md) — port env-var convention.
