# docker-compose

[IFED](../../README.md) / [Docs](../README.md) / [Deploy](README.md) / docker-compose

Local development with the full IFED stack.

## Prerequisites

Generate local TLS certificates before starting the stack:

```bash
./temporal/generate_certs.sh
./auth/forward/generate_local_secret.sh
```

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

Pass `--server` explicitly when targeting the local stack, or set `IFED_SERVER` to its URL.

PyTorch examples run through Python:

```bash
cd examples/pytorch-builder
uv sync
./setup.sh
uv run python iris.py http://localhost:15080
```

Use `http://localhost:15004` to bypass the gateway during local development.
For Kotlin tasks, the CLI supports the dev-only Docker alias:

```bash
IFED_DEV_MODE=1 java -jar tool/build/libs/tool-*-all.jar \
  task run examples/kotlin-counter --server docker
```

On first use through the gateway, the tool gets a 401 from the bearer middleware, discovers the local server's device-flow settings, prompts for Google sign-in, caches the token for that server, and retries. Configure the discovery settings below before testing fresh login through the gateway.

## Auth in Docker

The API gateway (Traefik on port 15080) enforces auth on protected routes. Three middleware services handle different flows:

| Middleware | Routes | Mechanism | Status in Docker |
|---|---|---|---|
| `auth-bearer` | `/driver/*`, `/executor/*` | Google OIDC JWT validation | needs a client ID matching the discovered device-flow client |
| `auth-forward` | `/temporal/*` | Browser OAuth (cookie session) | needs Google OAuth client credentials in `auth/forward/.private/config.docker.env` |
| `auth-apikey` | `/assigner/v2/log:ingest` | GCP API key lookup | needs `GOOGLE_APPLICATION_CREDENTIALS` |
| `auth-agent` | `/assigner/v2/*` (except `log:ingest`) | JB JWT first, GCP API key fallback | needs test keys (see below) |

By default the agent-hive connects directly to `http://assigner:8000`, bypassing the gateway and all auth middleware. To exercise auth end-to-end, see [Testing agent auth](#testing-agent-auth).

### Testing bearer auth (CLI / API)

For a fresh login, add a dedicated Google installed-app device-flow client's settings to `auth/apikey/.private/config.docker.env`:

```text
IFED_LOGIN_CLIENT_ID=<device-flow-client-id>
IFED_LOGIN_CLIENT_SECRET=<device-flow-client-secret>
```

Set `OAUTH2_PROXY_CLIENT_ID` to the same client ID in `auth/bearer/.private/config.docker.env`. The bearer service validates the resulting Google token against that audience. Do not use the confidential browser OAuth client secret from `auth-forward` for CLI discovery.

Verify manually:

```bash
# Should return 401
curl -s -o /dev/null -w "%{http_code}" http://localhost:15080/driver/v1/task

# Should return 200 after device-flow settings are configured
curl -s -o /dev/null -w "%{http_code}" http://localhost:15080/.well-known/ifed-login
```

### Testing forward auth (Temporal UI)

Requires a Google OAuth client ID and secret. Add these values to the generated `auth/forward/.private/config.docker.env`:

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
  uv run --project examples/pytorch-builder python examples/pytorch-builder/iris.py http://localhost:15080
```

## Environment configuration

Each service reads `config.docker.env` from its module directory. Auth services support an additional `auth/<service>/.private/config.docker.env` (gitignored) for secrets.

## See also

- [TLS](tls.md) — certificate generation.
- [Auth](../dev/auth.md) — OAuth architecture.
- [Build](../dev/build.md) — building the tool.
