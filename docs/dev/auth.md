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
│  /assigner/v2/* (rest)   ──► [auth-agent]    ──► ifed session or API key │
│  /auth/v1/session:*           ──► [auth-apikey svc] ─► id token → session│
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
- [`ifed login --server <URL>`](../cli/login.md) fetches that server's public device-flow client settings from `/.well-known/ifed-login` and saves credentials in a server-specific file shared with the Python SDK.
- The CLI also initiates the device flow lazily — only when a 401 is returned. Tokens are cached locally; users see a one-time browser prompt.
- The Python SDK never starts device login. It reuses/refreshes the matching server's CLI cache, including its `client_id` and `client_secret`; otherwise it raises an error with [setup instructions](../tasks/pytorch/running.md#select-remote-agents).

The gateway exposes the discovery path without bearer authentication. `auth/apikey` serves it only when `IFED_LOGIN_CLIENT_ID` and `IFED_LOGIN_CLIENT_SECRET` are both configured. These values must identify a dedicated installed-app device-flow client, and the bearer validator must accept that client ID as its audience. Do not use the confidential browser OAuth client here. In Kubernetes, `loginConfigSecret` points to an optional Secret with those two environment keys; private deployment configuration must provision it before new CLI logins are enabled. Without the Secret, the endpoint returns 404 and existing sessions continue to work.

## Agent auth (agent → assigner)

Agent↔assigner traffic is validated by the `auth/apikey` forwardAuth service — the same service that guards log ingest. There is no auth logic inside the assigner itself.

Every `/assigner/v2/*` request must carry `Authorization: Bearer <token>`. The gateway returns **401** on failure before the request reaches the assigner.

### Validation flow

The `auth/apikey` service checks the bearer token on `/auth/v1/agent:validate` in order:

1. **ifed session token** — RS256-verified against `IFED_SESSION_SIGNING_KEY`'s public part. Required: `iss=ifed-session`, `token_use=access`, `aud` contains `ide`, a `user_id` claim, and unexpired. Minted by the session exchange below (raw JBA id tokens are no longer accepted here).
2. **GCP API key** — validated against the GCP API key service with TTL caching. Used by both log ingest agents and hive agents that do not have a JB license.

(The `/auth/v1/jwt:validate` endpoint still RS256-verifies raw JB JWTs against `IFED_AUTH_PROOF_KEY_SPEC` — `aud` ∈ {ide, toolbox} + `user_id` — and is used by the session exchange to validate the incoming id token.)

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

`AssignerClient` installs a Ktor `onRequest` plugin that attaches `Authorization: Bearer <token>` to every
`/assigner/v2/*` request. The token comes from one of two mutually-exclusive modes (the session mode wins):

- **Session mode** (`AgentConfig.accessTokenProvider`): the embedder (e.g. the IDE plugin) supplies a
  short-lived JBA token. `AssignerClient` takes an `AuthAgentApi` (`AuthAgentClient`, the typed HTTP client
  for `/auth/v1/session:*`); a `SessionTokenManager` exchanges the JBA token once for an ifed session token
  and keeps it fresh (proactive + on-401 refresh, single-flight). This is the durable, employee-gated path.
- **Static mode** (`AgentConfig.accessToken` — CLI `--access-token` / `IFED_ACCESS_TOKEN`, hive agents):
  an already-usable credential (GCP API key or pre-minted token) sent as-is. Not a JBA token, so it is not
  put through the session exchange.

## Session-token exchange (JetBrains-employee gate)

The JBA id token expires ~10 min after login, so a long-running agent cannot present it directly for
the life of a session. Instead the agent exchanges it **once** for an ifed-minted session token:

1. `POST /auth/v1/session:create` with `Authorization: Bearer <token>`, where the token is the IDE's JBA
   credential. Two shapes are accepted, both verified against the JetBrains JWKS
   (`oauth.account.jetbrains.com`, RS256 **or** ES256):
   - the **OAuth access token** (preferred; refresh-backed, so it's fresh even hours after login) —
     employee gate is `user_state == "INTERNAL"`;
   - the **JBA id token** (fallback, e.g. remote-dev hosts) — employee gate is the `email` claim ending
     with `@jetbrains.com` (`IFED_SESSION_ALLOWED_EMAIL_DOMAIN`).
   Identity is taken from `global_user_id` (present in both). On success it returns
   `{ accessToken, refreshToken, expiresInSeconds }`:
   - `accessToken` — short-lived (`IFED_SESSION_ACCESS_TTL_MINUTES`, default 60), `iss=ifed-session`,
     `aud=[ide]`, `user_id`, RS256-signed by `IFED_SESSION_SIGNING_KEY`.
   - `refreshToken` — longer-lived (`IFED_SESSION_REFRESH_TTL_HOURS`, default 24), carries `user_id`;
     the employee gate is enforced at create and re-checked when the client re-bootstraps after this
     token's TTL, so refresh itself only re-validates our own signature/expiry.
   Non-employees are rejected with **403**.
2. `POST /auth/v1/session:refresh` with `Authorization: Bearer <refreshToken>` returns a fresh access token
   (and a rotated refresh token). The employee gate is enforced at create time and re-checked whenever
   the client re-bootstraps after the refresh token's TTL, so refresh only re-validates our own
   signature/expiry. When the refresh token expires it returns **401**, and the agent re-bootstraps via
   `create` (with a fresh access token — no interactive re-login needed while the JBA session is alive).

This moves the "only JetBrains employees are affected" guarantee **server-side**: `/assigner/v2/*` now
accepts the ifed session token (or a GCP API key), and **no longer accepts a raw JBA id token**, so a
modified/bypassed IDE client cannot collect data for a non-employee. Session tokens are stateless
(signed, not stored); the refresh TTL bounds how long a departed employee stays authorized.

**Migration:** any agent/CLI path that previously sent a raw JB id token on `/assigner/v2/*` must move
to the session flow (`ifed agent` embedders via `AgentConfig.accessTokenProvider`) or use a GCP API
key. Hive agents using GCP API keys are unaffected.

### Session configuration (`auth/apikey`)

| Variable                             | Default          | Purpose                                                    |
| ------------------------------------ | ---------------- | ---------------------------------------------------------- |
| `IFED_SESSION_SIGNING_KEY`           | —                | RSA private key (JWK JSON or PEM) that signs session tokens. Absent → exchange disabled. |
| `IFED_SESSION_KEY_ID`                | key's `kid`      | Overrides the JWS `kid` header.                            |
| `IFED_SESSION_ACCESS_TTL_MINUTES`    | `60`             | Access-token lifetime.                                     |
| `IFED_SESSION_REFRESH_TTL_HOURS`     | `24`             | Refresh-token lifetime (bounds post-departure exposure).   |
| `IFED_SESSION_ALLOWED_EMAIL_DOMAIN`  | `jetbrains.com`  | Employee email-domain gate applied at create and refresh.  |

### Signing key provisioning

`IFED_SESSION_SIGNING_KEY` is the one high-value secret: it can mint session tokens for any user, so
only the `oauth-apikey` service ever holds it. It is **not** stored in git or `values.yaml`. Instead it
lives in GCP Secret Manager (one per environment) and is synced into a k8s Secret at deploy time by
`auth/apikey/{stgn,prod}/upgrade.sh` (`sync_gcp_secret`), which the deployment reads via `secretKeyRef`
(`sessionSigningSecret` in `values.yaml`). No other service needs it; the same `oauth-apikey` service
validates tokens with the public half.

Generate a key and store it (PKCS#8 PEM; the service accepts PEM or single-line JWK JSON):

```bash
openssl genrsa 2048 | openssl pkcs8 -topk8 -nocrypt -out ifed-session.pem

# stgn and prod get SEPARATE keys
gcloud secrets create ifed-stgn-session-signing-key --data-file=ifed-session.pem --project=jetbrains-fed-compute
# (repeat with a fresh key for ifed-prod-session-signing-key)

rm ifed-session.pem   # the private key now lives only in Secret Manager
```

Deploying `oauth-apikey` then syncs it automatically. Staging and production deployments require
this key: failures to fetch or sync it stop deployment, and the pod requires the Kubernetes Secret.
**Access:** whoever runs the deploy needs
`roles/secretmanager.secretAccessor` on the secret; rotation needs `secretVersionAdder`. The pod itself
reads the value from the in-cluster k8s Secret and never calls GCP. Rotate by adding a new secret
version and redeploying; existing tokens age out within the refresh TTL.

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
