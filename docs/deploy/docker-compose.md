# docker-compose

[IFED](../../README.md) / [Docs](../README.md) / [Deploy](README.md) / docker-compose

For local development with the full IFED stack.

## Prerequisites

Generate TLS certificates first:

```bash
cd temporal && ./generate_certs.sh
```

See [TLS](tls.md).

## Start the stack

```bash
docker-compose up --build
```

This launches Temporal, the IFED services (driver, assigner, executor, artifact storage), the API gateway, and the auth services.

## Ports

See [ports](../dev/ports.md). Key ones:

| Service          | Host port |
|------------------|-----------|
| Temporal gRPC    | 50000     |
| Temporal HTTP    | 50001     |
| Artifact storage | 50003     |
| Driver           | 50004     |
| Assigner         | 50005     |
| Executor         | 50006     |
| Temporal UI      | 50007     |
| API gateway      | 50080     |

## Environment configuration

Each service reads its `config.docker.env` from its module directory. Edit those files (or override via `docker-compose.yml`) to customize behavior locally.

## Auth wiring

Local docker-compose includes the same OAuth services as production (`auth/forward/`, `auth/bearer/`, `auth/apikey/`). For dev convenience, the API gateway can be bypassed by hitting the service ports directly (50004–50006).

## See also

- [TLS](tls.md) — certificate generation.
- [Auth](../dev/auth.md) — OAuth services.
- [Build](../dev/build.md) — building the tool to talk to the local stack.
