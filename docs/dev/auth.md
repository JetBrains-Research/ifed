# Auth

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Auth

IFED uses Google OAuth 2.0 with three forwardAuth services orchestrated through Traefik.

## Architecture

```text
┌─────────────────────────────────────────────────────────────────┐
│                    API gateway (Traefik)                        │
├─────────────────────────────────────────────────────────────────┤
│                                                                 │
│  /temporal/*  ──► [oauth-forward]  ──► browser OAuth (cookies) │
│  /driver/*    ──► [oauth-bearer]   ──► JWT token validation    │
│  /assigner/log:ingest ──► [oauth-apikey] ──► GCP API key       │
│  /assigner/* (rest)   ──► (no auth) ──► agent connections      │
│                                                                 │
└─────────────────────────────────────────────────────────────────┘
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

## OAuth API key (agent log ingest)

[`auth/apikey/`](../../auth/apikey/) — custom forwardAuth service that validates a GCP API key.

- Use case: agent → assigner log forwarding (`/assigner/log:ingest`). Agents send a GCP API key in a header; the service verifies the key against the project.
- This is **not** OAuth; it's an API key check. Lives in the auth tree because it's a Traefik forwardAuth service.

## Routing through Traefik

Static config: [`api-gate/`](../../api-gate/). Each service is mounted under a path prefix, with a forwardAuth middleware referenced by name (e.g., `oauth-forward@kubernetescrd`, `oauth-bearer@kubernetescrd`, `oauth-apikey@kubernetescrd`). The CRD-style names are populated by the Helm charts.

## OAuth credentials

OAuth client credentials are stored as a single JSON secret in GCP Secret Manager (one per environment):

```bash
echo '{"client_id":"...","client_secret":"...","allowed_email_domain":"jetbrains.com","cookie_secret":"..."}' | \
  gcloud secrets versions add ifed-stgn-oauth-credentials --data-file=- --project=jetbrains-fed-compute
```

After updating the secret, redeploy `auth/forward/`:

```bash
./auth/forward/stgn/upgrade.sh
```

See [docker-compose](../deploy/docker-compose.md) for the local-dev wiring (auth services run in Docker for local-dev too) and [helm](../deploy/helm.md) for the deployed config.

## See also

- [Architecture](architecture.md) — where the API gateway sits.
- [Log pipeline](log-pipeline.md) — `oauth-apikey` flow.
- [Deploy: docker-compose](../deploy/docker-compose.md) — local auth wiring.
