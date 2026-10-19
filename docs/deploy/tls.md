# TLS

[IFED](../../README.md) / [Docs](../README.md) / [Deploy](README.md) / TLS

Temporal connections use TLS. Generate local certificates before starting Docker Compose
or local services:

```bash
cd temporal && ./generate_certs.sh
```

The generated files in `temporal/certs/` are local development credentials. Hosted
operators should supply their own certificate authority, server certificate, and
client certificate through their deployment configuration.

| File | Purpose |
| --- | --- |
| `temporal/certs/ca.cert` | Certificate authority |
| `temporal/certs/cluster.pem` | Server certificate |
| `temporal/certs/cluster.key` | Server key |
| `temporal/certs/client.pem` | Client certificate |
| `temporal/certs/client.key` | Client key |
