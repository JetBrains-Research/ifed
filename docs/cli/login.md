# ifed login

[IFED](../../README.md) / [Docs](../README.md) / [CLI](README.md) / login

Sign in to the selected IFED server and save credentials for the CLI and Python SDK:

```bash
ifed login --server https://your-ifed-server.example
```

The CLI fetches `/.well-known/ifed-login` from that server to obtain its dedicated
Google device-flow client settings. The server operator supplies those settings;
the browser OAuth client secret is separate and never returned. The CLI prints a
Google sign-in URL and device code. Open the URL, enter the code, and sign in
with an account authorized by that server.

Credentials are stored under `~/.ifed/credentials/` in a file keyed by server URL.
The CLI and Python SDK use the matching file and refresh expired ID tokens
automatically. The previous `~/.ifed/credentials.json` file is not used; run
`ifed login --server <URL>` once for each server you use.

Every invocation starts a fresh login, even when cached credentials exist. Run it
again to switch accounts or replace revoked credentials. The existing cache is
replaced only after successful authentication. The `--server` option currently
defaults to `prod` for existing installations; specify the intended server
explicitly.

Each credentials file contains `client_id`, `client_secret`, `access_token`,
`refresh_token`, `id_token`, and `expiry`. Both clients refresh using the OAuth
client details stored with the tokens.

The Python SDK never starts interactive login itself. Without usable credentials,
it raises an error directing you to `ifed login --server <URL>`. CI can supply
the matching credentials file through its secret store.
