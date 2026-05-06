# Auth

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Auth

IFED has four forward-auth services orchestrated through Traefik. Three guard human-facing routes (browser, CLI); one guards every agent connection to the assigner.

## Architecture

```text
┌─────────────────────────────────────────────────────────────────────┐
│                      API gateway (Traefik)                          │
├─────────────────────────────────────────────────────────────────────┤
│                                                                     │
│  /temporal/*       ──► [oauth-forward] ──► browser OAuth (cookies) │
│  /driver/*         ──► [oauth-bearer]  ──► JWT vs Google OIDC      │
│  /assigner/v2/*    ──► [oauth-agent]   ──► JWT vs LM JWKS          │
│                                          │  OR API key vs GCP      │
│                                          └► sets X-Agent-Id        │
│                                                                     │
└─────────────────────────────────────────────────────────────────────┘
```

## OAuth forward (browser auth)

[`auth/forward/`](../../auth/forward/) — wraps [traefik-forward-auth](https://github.com/thomseddon/traefik-forward-auth).

- Use case: browser-based access to the Temporal UI.
- Flow: redirects unauthenticated users to Google login; sets a session cookie on success.
- Protected routes: `/temporal/*`, `/_oauth`.

## OAuth bearer (CLI / API auth)

[`auth/bearer/`](../../auth/bearer/) — wraps [oauth2-proxy](https://oauth2-proxy.github.io/oauth2-proxy/).

- Use case: CLI/API access via JWT tokens.
- Flow: validates `Authorization: Bearer <token>` against Google OIDC.
- Protected routes: `/driver/*`.
- The CLI initiates the device flow lazily — only when a 401 is returned. Tokens are cached locally; users see a one-time browser prompt.

## OAuth agent (agent → assigner)

[`auth/agent/`](../../auth/agent/) — custom Kotlin Ktor forwardAuth service that authenticates every agent request to the assigner. Accepts two credential shapes on a single header:

```
Authorization: Bearer <jwt-or-api-key>
```

The service decides the path purely by structure: three non-empty dot-separated parts → JWT; otherwise → API key.

- **JWT path** (licensed agents, e.g. agents embedded in JetBrains IDEs). Validated via Nimbus JOSE+JWT against the JB License Manager JWKS:
  - RS256 signature verified with keys cached in-process from `JWKS_URL`. The cache uses an ahead-of-expiry refresh — public keys are reloaded periodically without blocking requests.
  - Required claims: `iss` (must equal `JWT_ISSUER`), `aud` (must equal `JWT_AUDIENCE`), `exp` (must be in the future), `iat`, `sub` (becomes the agent identity).
- **API-key path** (hive agents — they have no JB license). Validated via GCP `apikeys.googleapis.com/v2/keys:lookupKey`. Lifted from `auth/apikey/` and toggleable via `API_KEY_FALLBACK_ENABLED=true|false`.
- Validated tokens are cached in-process (`TOKEN_CACHE_TTL_SEC`, default 300s) so a single token costs one JWKS verification across many requests.
- On success the service sets `X-Agent-Id` on the response (forwarded to the assigner via `authResponseHeaders`) — extracted from the JWT claim `JWT_AGENT_ID_CLAIM` (default `sub`) or derived as `apikey:<sha256-prefix>` for the key path.
- Protected routes: every path under `/assigner/v2/*` (including `log:ingest`).

### Configuration

Env vars read at startup (defaults shown). See [`auth/agent/config.docker.env`](../../auth/agent/config.docker.env) and the helm `values.yaml` files:

| Variable                    | Default | Purpose                                                     |
| --------------------------- | ------- | ----------------------------------------------------------- |
| `PORT`                      | `4184`  | Listening port.                                             |
| `JWKS_URL`                  | —       | License Manager JWKS endpoint. JWT path is disabled if empty. |
| `JWT_ISSUER`                | —       | Expected `iss`. Required for the JWT path.                  |
| `JWT_AUDIENCE`              | —       | Expected `aud`. Required for the JWT path.                  |
| `JWT_AGENT_ID_CLAIM`        | `sub`   | Which claim becomes `X-Agent-Id`.                           |
| `JWKS_CACHE_TTL_SEC`        | `3600`  | Public-key TTL.                                             |
| `JWKS_REFRESH_INTERVAL_SEC` | `900`   | Background refresh cadence.                                 |
| `TOKEN_CACHE_TTL_SEC`       | `300`   | Per-token validation cache.                                 |
| `API_KEY_FALLBACK_ENABLED`  | `true`  | Whether non-JWT credentials are accepted.                   |
| `CACHE_TTL_SEC`             | `300`   | API-key validation cache.                                   |

## Agent side: how to send the credential

The agent always presents its credential as `Authorization: Bearer <value>` on every assigner call. The same value covers both `assign`/`propose`/`submit`/`resolveDependencies` and `log:ingest`.

### CLI (`ifed task` / `ifed agent`)

```bash
# Inline flag
ifed agent http://server.example/ ./datastore --credential <jwt-or-api-key>

# Or via env var (preferred for scripts/CI)
export IFED_AGENT_CREDENTIAL=<jwt-or-api-key>
ifed agent http://server.example/ ./datastore
```

Inside JetBrains IDEs the JWT is provided by the License Manager integration — there is no `proof → token` exchange anymore; the LM-issued JWT is presented directly.

### Agent hive (k8s)

Set `IFED_AGENT_CREDENTIAL` on the hive pod's env (typically a GCP API key, since hive agents have no JB license). All agents spawned by that pod share the same credential.

### Programmatic (Agent SDK)

```kotlin
AgentFactory.create(
  AgentConfig(
    serverEndpoint = "https://...",
    population = "/",
    version = Version.parse("1.0.0"),
    cacheDir = cacheDir,
    credential = "<jwt-or-api-key>",   // attached by AssignerClient on every request
  )
)
```

`AssignerClient` installs Ktor's `DefaultRequest` plugin so the header is injected once and applied uniformly. There is no separate "log token"; the credential authenticates the whole assigner surface.

## Routing through Traefik

Static config: [`api-gate/routing.yml`](../../api-gate/routing.yml). Each route picks a forwardAuth middleware:

```yaml
auth-agent:
  forwardAuth:
    address: http://auth-agent:4184
    authRequestHeaders:  [Authorization]
    authResponseHeaders: [X-Agent-Id]
```

The `assigner-route` (PathPrefix `/assigner/`) and `assigner-log-ingest-route` both reference `auth-agent`. The gateway returns 401 before the request reaches the assigner if the credential is missing or invalid.

## OAuth credentials

OAuth client credentials for the *browser* and *Google-OIDC* flows are stored as a single JSON secret in GCP Secret Manager (one per environment):

```bash
echo '{"client_id":"...","client_secret":"...","allowed_email_domain":"jetbrains.com","cookie_secret":"..."}' | \
  gcloud secrets versions add ifed-stgn-oauth-credentials --data-file=- --project=jetbrains-fed-compute
```

After updating the secret, redeploy `auth/forward/`:

```bash
./auth/forward/stgn/upgrade.sh
```

The agent JWKS URL / issuer / audience are set in [`auth/agent/stgn/values.yaml`](../../auth/agent/stgn/values.yaml) and [`auth/agent/prod/values.yaml`](../../auth/agent/prod/values.yaml) under `env:` — they are not secrets.

## See also

- [Architecture](architecture.md) — where the API gateway sits.
- [Log pipeline](log-pipeline.md) — log forwarding now flows through `auth-agent` too.
- [Agent SDK](agent-sdk.md) — embedding a federated client in your own JVM app.
