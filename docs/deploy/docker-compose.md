# docker-compose

[IFED](../../README.md) / [Docs](../README.md) / [Deploy](README.md) / docker-compose

Local development with the full IFED stack.

## Prerequisites

TLS certificates are committed in `temporal/certs/` — no generation step needed.

Build the CLI tool:

```bash
./gradlew :tool:shadowJar
```

## Start the stack

```bash
docker compose up --build
```

First build takes a while (Gradle builds, libtorch download, C++ compilation). Subsequent builds use Docker layer cache.

The stack includes: Temporal (database + server + UI), IFED services (driver, assigner, executor, artifact storage), agent hive, API gateway, auth services, and the `bridge-seed` service that builds and publishes the PyTorch agent bridge to the local artifact storage.

## Ports

| Service          | Host port | Auth required |
|------------------|-----------|---------------|
| API gateway      | 15080     | yes (see below) |
| Temporal gRPC    | 15000     | no |
| Temporal HTTP    | 15001     | no |
| Artifact storage | 15003     | no |
| Driver           | 15004     | no |
| Assigner         | 15005     | no |
| Executor         | 15006     | no |

See [ports](../dev/ports.md).

## Running tasks

`--server` defaults to `prod`, so always pass it explicitly when targeting the local stack.

Direct service ports bypass the API gateway and auth — simplest path for local development:

```bash
IFED_STORAGE_TYPE=http IFED_STORAGE_HTTP_ENDPOINT=http://localhost:15003 \
  java -jar tool/build/libs/tool-*-all.jar task run examples/pytorch-iris-classification \
    --server http://localhost:15004
```

Through the API gateway (exercises auth):

```bash
IFED_STORAGE_TYPE=http IFED_STORAGE_HTTP_ENDPOINT=http://localhost:15003 \
  java -jar tool/build/libs/tool-*-all.jar task run examples/pytorch-iris-classification \
    --server http://localhost:15080
```

The `docker` alias is shorthand for that: gateway on 15080 plus HTTP artifact storage on 15003, so both env vars fall away. It is dev-only, so set `IFED_DEV_MODE=1`:

```bash
IFED_DEV_MODE=1 java -jar tool/build/libs/tool-*-all.jar \
  task run examples/pytorch-iris-classification --server docker
```

On first use through the gateway, the tool gets a 401 from the bearer middleware, triggers Google device flow (one-time browser prompt to sign in with your JetBrains account), caches the token to `~/.ifed/credentials.json`, and retries. Subsequent runs reuse the cached token.

## Auth in Docker

The API gateway (Traefik on port 15080) enforces auth on protected routes. Three middleware services handle different flows:

| Middleware | Routes | Mechanism | Status in Docker |
|---|---|---|---|
| `auth-bearer` | `/driver/*`, `/executor/*` | Google OIDC JWT validation | works out of the box |
| `auth-forward` | `/temporal/*` | Browser OAuth (cookie session) | needs Google OAuth client credentials in `auth/forward/.private/config.docker.env` |
| `auth-apikey` | `/assigner/v2/log:ingest` | GCP API key lookup | needs `GOOGLE_APPLICATION_CREDENTIALS` |
| `auth-agent` | `/assigner/v2/*` (except `log:ingest`) | JB JWT first, GCP API key fallback | needs test keys (see below) |

By default the agent-hive connects directly to `http://assigner:8000`, bypassing the gateway and all auth middleware. To exercise auth end-to-end, see [Testing agent auth](#testing-agent-auth).

### Testing bearer auth (CLI / API)

Works immediately — the `auth-bearer` service validates JWT tokens against Google's public JWKS endpoint. The CLI tool's device flow produces valid JetBrains-domain tokens.

Verify manually:

```bash
# Should return 401
curl -s -o /dev/null -w "%{http_code}" http://localhost:15080/driver/v1/task

# Should return 200 (requires prior 'ifed task run --server http://localhost:15080')
TOKEN=$(python3 -c "import json; print(json.load(open('$HOME/.ifed/credentials.json'))['id_token'])")
curl -s -o /dev/null -w "%{http_code}" -H "Authorization: Bearer $TOKEN" http://localhost:15080/executor/v1/catalog
```

### Testing forward auth (Temporal UI)

Requires a Google OAuth client ID and secret. Create `auth/forward/.private/config.docker.env`:

```
PROVIDERS_GOOGLE_CLIENT_ID=<your-google-client-id>
PROVIDERS_GOOGLE_CLIENT_SECRET=<your-google-client-secret>
```

Without this file `auth-forward` exits on startup and the `/temporal/*` route returns 500. The rest of the stack is unaffected.

### Testing API key auth (agent logs)

Requires GCP application default credentials that can call `apikeys.googleapis.com`. Mount or set `GOOGLE_APPLICATION_CREDENTIALS` in `auth/apikey/config.docker.env`. Without credentials `auth-apikey` exits on startup and `/assigner/v2/log:ingest` returns 502. Agent log forwarding is disabled; the rest of the stack is unaffected.

### Testing agent auth

Route agents through the gateway with an API key or JB access token:

```bash
IFED_ACCESS_TOKEN=<your-api-key-or-jwt> \
  IFED_SERVER_ENDPOINT=http://api-gate:8000 docker compose up --build
```

The `auth-agent` middleware tries JB JWT validation first, then falls back to GCP API key lookup. Without `IFED_ACCESS_TOKEN`, agents connecting through the gateway get 401.

## Running all examples

The test suite has a `docker` mode that starts the stack, runs every example against it, and tears down:

```bash
./examples/test.sh docker
./examples/test.sh docker --filter pytorch-iris
```

## Testing auth locally

Route agents through the API gateway by overriding `IFED_SERVER_ENDPOINT`:

```bash
IFED_SERVER_ENDPOINT=http://api-gate:8000 docker compose up --build
```

This sends agent-hive traffic through Traefik's `auth-agent` middleware. The hive needs a valid access token — see [Testing agent auth](#testing-agent-auth).

Run a task through the gateway (triggers Google device flow on first use):

```bash
IFED_STORAGE_TYPE=http IFED_STORAGE_HTTP_ENDPOINT=http://localhost:15003 \
  java -jar tool/build/libs/tool-*-all.jar task run examples/pytorch-iris-classification \
    --server http://localhost:15080
```

## Environment configuration

Each service reads `config.docker.env` from its module directory. Auth services support an additional `auth/<service>/.private/config.docker.env` (gitignored) for secrets.

## See also

- [TLS](tls.md) — certificate generation.
- [Auth](../dev/auth.md) — OAuth architecture.
- [Build](../dev/build.md) — building the tool.
