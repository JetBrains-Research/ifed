# ifed login

[IFED](../../README.md) / [Docs](../README.md) / [CLI](README.md) / login

Sign in with Google and save credentials for the CLI and Python SDK:

```bash
ifed login
```

The command prints a Google sign-in URL and a device code. Open the URL in your
browser, enter the code, and sign in with an authorized account (`@jetbrains.com`
for the hosted servers). The command waits for sign-in to finish, then saves
credentials to `~/.ifed/credentials.json`.

The CLI and Python SDK reuse those credentials and refresh expired ID tokens
automatically. Production and staging accept the same credentials, so `login`
has no `--server` option.

Every invocation starts a fresh login, even when cached credentials exist. Run it
again to switch accounts or replace revoked credentials. The existing cache is
replaced only after successful authentication.

The credentials file contains `client_id`, `client_secret`, `access_token`,
`refresh_token`, `id_token`, and `expiry`. Both clients refresh using the OAuth
client details stored with the tokens. Files from older versions that lack
`client_id` or `client_secret` require a fresh `ifed login`.

The Python SDK never starts interactive login itself. Without usable credentials,
it raises an error directing you to `ifed login`. CI uses the same file, supplied
through its secret store; no token environment variable is needed.
