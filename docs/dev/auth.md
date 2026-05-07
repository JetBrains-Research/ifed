# Auth

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Auth

IFED uses three Traefik forwardAuth services for human-facing routes, and a JBF JWT flow built into the assigner for agent connections.

## Architecture

```text
┌─────────────────────────────────────────────────────────────────────┐
│                      API gateway (Traefik)                          │
├─────────────────────────────────────────────────────────────────────┤
│                                                                     │
│  /temporal/*            ──► [oauth-forward] ──► browser OAuth      │
│  /driver/*              ──► [oauth-bearer]  ──► JWT vs Google OIDC │
│  /assigner/v2/log:ingest ──► [oauth-apikey] ──► GCP API key        │
│  /assigner/v2/* (rest)  ──► (no gateway auth)                      │
│                                                                     │
└─────────────────────────────────────────────────────────────────────┘
         │
         ▼  all /assigner/v2/* (including log:ingest)
┌─────────────────────────────────────────────────────────────────────┐
│                    Assigner (internal JWT auth)                     │
│  GET /assigner/v1/auth/token?proof=…  →  session JWT (no auth)     │
│  all /assigner/v2/* routes validate session JWT → 407 on failure   │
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

## JBF agent auth (agent → assigner)

Auth for agent↔assigner traffic is implemented inside the assigner itself (`assigner/server/src/main/kotlin/Auth.kt`). There is no Traefik forwardAuth service for this path.

### Token exchange

Agents first exchange a proof JWT for a session JWT:

```
GET /assigner/v1/auth/token?proof=<proof-jwt>
```

- No `Authorization` header required on this endpoint.
- The response body is the raw session JWT string (`text/plain`).

**Proof validation** (`ProofValidator`): the proof is RS256-verified against `AUTH_PROOF_KEY_SPEC` (a JWKS URL or PEM-encoded RSA public key). The proof's expiry is deliberately not checked. Required: audience must contain `ide` or `toolbox`; payload must include a `user_id` claim. Any exception returns false — the server never throws.

**Session JWT generation** (`TokenGenerator`): signed with Ed25519 (`EdDSA`). Contains exactly two claims:
- `exp` — current time + `AUTH_EXPIRATION_MIN` minutes.
- `ssh` — `sha256Hex(AUTH_SECRET)` (lowercase hex of the raw secret bytes).

If the proof is valid the token is signed with `goodKey`; if invalid or absent it is signed with `badKey`. The endpoint never rejects — it always returns a JWT.

### Session JWT validation

Every `/assigner/v2/*` route validates the session JWT before the handler runs (`TokenValidator`):

1. Strip `Bearer ` prefix from `Authorization` header.
2. Verify the Ed25519 signature against `goodKey`'s public key.
3. Check `exp` — Nimbus rejects expired tokens.
4. Check `ssh` claim equals `sha256Hex(AUTH_SECRET)`.

Returns HTTP **407** on any failure. Auth is disabled entirely if any `AUTH_*` env var is absent.

### Configuration

All env vars are read at assigner startup:

| Variable              | Default | Purpose                                                  |
| --------------------- | ------- | -------------------------------------------------------- |
| `AUTH_GOOD_KEY_JWK`   | —       | Ed25519 key pair (JWK JSON) used for valid proofs.       |
| `AUTH_BAD_KEY_JWK`    | —       | Ed25519 key pair (JWK JSON) used for invalid proofs.     |
| `AUTH_SECRET`         | —       | Secret whose SHA-256 hex is embedded in every token.     |
| `AUTH_PROOF_KEY_SPEC` | —       | JWKS URL (`https://…`) or PEM RSA public key for proofs. |
| `AUTH_EXPIRATION_MIN` | `60`    | Session JWT lifetime in minutes.                         |

If any of the first four are absent, the assigner starts without internal auth (all `/assigner/v2/*` routes are unprotected).

### Client side

`AssignerClient` accepts a `credential` (the proof token). It exchanges it lazily for a session JWT via `GET /assigner/v1/auth/token`, caches the result until 60 s before expiry, and attaches it as `Authorization: Bearer <session-jwt>` on every request via a Ktor `onRequest` interceptor.

## Routing through Traefik

Static config: [`api-gate/routing.yml`](../../api-gate/routing.yml). The assigner routes carry no gateway-level auth middleware except for log ingest:

```yaml
assigner-log-ingest-route:   # Path /assigner/v2/log:ingest, priority 100
  middlewares: [auth-apikey]  # GCP API key check (see OAuth API key section below)

assigner-route:               # PathPrefix /assigner/
  # no middleware — assigner validates JWT internally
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
