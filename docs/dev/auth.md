# Auth

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Auth

IFED uses three Traefik forwardAuth services: two for human-facing routes and one (`auth/apikey`) shared by agent connections and log ingest.

## Architecture

```text
┌─────────────────────────────────────────────────────────────────────┐
│                      API gateway (Traefik)                          │
├─────────────────────────────────────────────────────────────────────┤
│                                                                     │
│  /temporal/*             ──► [oauth-forward] ──► browser OAuth     │
│  /driver/*               ──► [oauth-bearer]  ──► JWT vs Google OIDC│
│  /assigner/v2/log:ingest ──► [oauth-apikey]  ──► GCP API key       │
│  /assigner/v2/* (rest)   ──► [oauth-apikey]  ──► JB JWT or API key │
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

## Agent auth (agent → assigner)

Agent↔assigner traffic is validated by the `auth/apikey` forwardAuth service — the same service that guards log ingest. There is no auth logic inside the assigner itself.

Every `/assigner/v2/*` request must carry `Authorization: Bearer <token>`. The gateway returns **401** on failure before the request reaches the assigner.

### Validation flow

The `auth/apikey` service checks the bearer token in order:

1. **API key** — set lookup against `AUTH_API_KEYS`. Fast path, no crypto. Intended for hive agents that do not have a JB license.
2. **JB JWT** — RS256-verified against the public keys from `AUTH_PROOF_KEY_SPEC`. Required claims: audience must contain `ide` or `toolbox`; payload must include a `user_id` claim. Expiry is checked by Nimbus automatically.
3. **GCP API key** — validated against the GCP API key service (used by log ingest agents).

### Public key caching

`JwtValidator` holds a single long-lived `JWKSource` instance (Nimbus JOSE `JWKSourceBuilder`). When `AUTH_PROOF_KEY_SPEC` is a JWKS URL (`https://…`), Nimbus fetches the key set on first use and refreshes it automatically on cache miss or TTL expiry — no service restart needed when keys rotate. When `AUTH_PROOF_KEY_SPEC` is a PEM-encoded RSA public key, the key is parsed once at startup.

### Configuration

All env vars are read at `auth/apikey` startup:

| Variable              | Default | Purpose                                                             |
| --------------------- | ------- | ------------------------------------------------------------------- |
| `AUTH_PROOF_KEY_SPEC` | —       | JWKS URL (`https://…`) or PEM RSA public key for JB JWT validation. |
| `AUTH_API_KEYS`       | —       | Comma-separated API keys accepted for hive agents.                  |

If both are absent, only GCP API key validation is active (log ingest path only).

### Client side

Agents pass their credential (JB JWT or API key) as `Authorization: Bearer <token>` on every `/assigner/v2/*` request. `AssignerClient` installs a Ktor `onRequest` plugin that injects the header if a `credential` was supplied. No token exchange is performed — the credential is used as-is for the lifetime of the client.

For hive agents, the credential is an API key read from `IFED_AGENT_CREDENTIAL`.

## Routing through Traefik

Static config: [`api-gate/routing.yml`](../../api-gate/routing.yml). All assigner routes go through `auth-apikey`; log ingest uses a higher-priority rule with the same middleware:

```yaml
assigner-log-ingest-route:   # Path /assigner/v2/log:ingest, priority 100
  middlewares: [auth-apikey]  # GCP API key check

assigner-route:               # PathPrefix /assigner/
  middlewares: [auth-apikey]  # JB JWT or API key check
```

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

## See also

- [Architecture](architecture.md) — where the API gateway sits.
- [Log pipeline](log-pipeline.md) — `oauth-apikey` flow for log ingest.
- [Deploy: docker-compose](../deploy/docker-compose.md) — local auth wiring.
