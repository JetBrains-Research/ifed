# Deployment

[IFED](../../README.md) / [Docs](../README.md) / Deploy

Start a local development stack with [Docker Compose](docker-compose.md). Generate
[local TLS certificates](tls.md) before the first run.

The JetBrains-hosted cluster configuration and operational runbooks are maintained
in a private deployment overlay. Provider-neutral persistent Compose and Helm
installation guides are being prepared for the public release.

## Optional deployment overlay

Operators can keep environment values and scripts in a separate versioned checkout.
Place files under its `overlay/` directory using the same relative paths as this
repository, then materialize them in an IFED checkout:

```bash
./script/use-deployment-overlay.sh /path/to/deployment-checkout
```

The source build and local development stack do not require an overlay.
