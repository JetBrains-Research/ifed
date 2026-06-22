# Auth

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Auth

IFED uses three Traefik forwardAuth services: two for human-facing routes and one (`auth/apikey`) shared by agent connections and log ingest.

## Architecture

```text
┌─────────────────────────────────────────────────────────────────────┐
│                      API gateway (Traefik)                          │
├─────────────────────────────────────────────────────────────────────┤
│                                                                     │
│  /temporal/*             ──► [auth-forward]  ──► browser OAuth     │
│  /driver/*, /executor/*  ──► [auth-bearer]   ──► JWT vs Google OIDC│
│  /assigner/v2/log:ingest ──► [auth-apikey]   ──► GCP API key       │
│  /assigner/v2/* (rest)   ──► [auth-agent]    ──► JB JWT or API key │
│                                                                     │
└─────────────────────────────────────────────────────────────────────┘
```

## OAuth forward (browser auth)

[`auth/forward/`](../../auth/forward/) — wraps [traefik-forward-auth](https://github.com/thomseddon/traefik-forward-auth).

- Use case: browser-based access to the Temporal UI.
- Flow: redirects unauthenticated users to Google login; sets a session cookie on success.
- Protected routes: `/temporal/*`, `/_oauth`.
- Cookie names are environment-scoped (`COOKIE_NAME`/`CSRF_COOKIE_NAME`: `_forward_auth_{prod,stgn}`). The prod cookie's `Domain=ifed.jbf.app` is also sent to the `stgn.ifed.jbf.app` subdomain; without distinct names, staging reads the prod cookie, fails to validate it, and returns a hard 401 (`AuthHandler` only redirects on a *missing* cookie, not an invalid one) instead of showing the login dialog.
- Switching account: picking a non-`jetbrains.com` account still mints a valid session cookie (the callback defers the domain check to `AuthHandler`), leaving you stuck on a 401. Recover via `/_oauth/logout`, which clears the cookie and (with `LOGOUT_REDIRECT` set to the Temporal UI) bounces back through Google's `select_account` chooser.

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

1. **JB JWT** — RS256-verified against the public keys from `IFED_AUTH_PROOF_KEY_SPEC`. Required claims: audience must contain `ide` or `toolbox`; payload must include a `user_id` claim. Expiry is checked by Nimbus automatically.
2. **GCP API key** — validated against the GCP API key service with TTL caching. Used by both log ingest agents and hive agents that do not have a JB license.

### Public key caching

`JwtValidator` holds a single long-lived `JWKSource` instance (Nimbus JOSE `JWKSourceBuilder`). When `IFED_AUTH_PROOF_KEY_SPEC` is a JWKS URL (`https://…`), Nimbus fetches the key set on first use and refreshes it automatically on cache miss or TTL expiry — no service restart needed when keys rotate. When `IFED_AUTH_PROOF_KEY_SPEC` is a PEM-encoded RSA public key, the key is parsed once at startup.

### Configuration

All env vars are read at `auth/apikey` startup:

| Variable              | Default | Purpose                                                             |
| --------------------- | ------- | ------------------------------------------------------------------- |
| `IFED_AUTH_PROOF_KEY_SPEC` | —       | JWKS URL (`https://…`) or PEM RSA public key for JB JWT validation. |
| `IFED_CACHE_TTL_SEC`       | `300`   | TTL in seconds for the GCP API key lookup cache.                    |

If `IFED_AUTH_PROOF_KEY_SPEC` is absent, only GCP API key validation is active.

### Client side

Agents pass their access token (JB JWT or API key) as `Authorization: Bearer <token>` on every `/assigner/v2/*` request. `AssignerClient` installs a Ktor `onRequest` plugin that resolves the token **per request** via a `suspend () -> String?` provider and injects the header (skipping it when the provider returns null). No token exchange is performed.

The access token can be supplied in three ways:

- **CLI flag**: `ifed agent --access-token <token>` — static, used as-is for the client's lifetime.
- **Env var**: `IFED_ACCESS_TOKEN=<token>` (the flag takes precedence if both are set) — also static.
- **`AgentConfig.accessTokenProvider`**: a `suspend () -> String?` lambda, called on every request. Embedders with short-lived tokens (e.g. the IDE plugin — JBA id tokens expire in ~8 min) pass a provider that mints a fresh token per call, so a long-running agent never presents an expired credential. Takes precedence over the static `accessToken`.

## Routing through Traefik

Static config: [`api-gate/routing.yml`](../../api-gate/routing.yml). Log ingest uses a higher-priority rule with GCP API key auth; remaining assigner routes use `auth-agent` (JWT-first with API key fallback):

```yaml
assigner-log-ingest-route:   # Path /assigner/v2/log:ingest, priority 100
  middlewares: [auth-apikey]  # → /auth/v1/apikey:validate  (GCP API key)

assigner-route:               # PathPrefix /assigner/
  middlewares: [auth-agent]   # → /auth/v1/agent:validate   (JB JWT or GCP API key)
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
