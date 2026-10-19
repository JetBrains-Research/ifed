# Docker Compose

[IFED](../../README.md) / [Docs](../README.md) / [Deploy](README.md) / Docker Compose

The local stack runs Temporal, IFED services, an agent hive, and an API gateway on one computer.
It does not require Kubernetes or a cloud account.

## Start

```bash
cd temporal && ./generate_certs.sh && cd ..
docker compose up --build
```

The first build downloads dependencies and compiles the native bridge. Subsequent builds reuse Docker layers.

## Try a task

Use the local driver endpoint or the development-only `docker` CLI target to bypass hosted authentication:

```bash
./gradlew :tool:shadowJar
IFED_DEV_MODE=1 java -jar tool/build/libs/tool-*-all.jar \
  task run examples/kotlin-counter --server docker
```

The Docker stack exposes the driver on `http://localhost:15004`, the assigner on
`http://localhost:15005`, and the gateway on `http://localhost:15080`. The gateway's
OAuth routes require your own provider configuration; direct local service ports do not.
See [ports](../dev/ports.md) for the full list.
