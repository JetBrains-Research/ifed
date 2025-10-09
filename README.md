# IFED Services

This is a platform for federated computations.

## Architecture

![Description](docs/images/arch.jpg)

## Development

### Build

- Build all services (without running tests): `./gradlew build -x test`
- Build and run all tests: `./gradlew build`

### Conventions

#### Environment variables

1. All the topics MUST start with `TOPIC_<service_name>` prefix. It allows creating them uniformly in docker compose.
2. All subscription names MUST be created with the same names as their topics.
3. All the services MUST have environment configuration in form of the files `config.{env-type}.env`, where `env-type`
   is
   one of the following: `dev`, `test`, `prod`.

#### Module structure

1. Modules form tree, source files are placed in leaves only
   Example:

  ```
  ifed
  ├─ aggregator
  │  ├─ api
  │  │  └─ src
  │  └─ service
  │     └─ src
   ```

2. Package names are the same as path to folder from the root, prefixed by project package prefix
   Example: `aggregator/service/api` classes have package `jetbrains.org.ifed.aggregator.service.api`
3. Proto-messages always have package suffix `proto`:
   Example: `jetbrains.org.ifed.aggregator.service.api.proto.AggregateRequest`
4. Do not use packages in filesystem, use them only in file declarations.
5. On every build.gradle.kts file should be `id("buildsrc.convention.kotlin-jvm")`

#### Docker

1. Dockerfiles are placed inside a project folder of the corresponding service.
2. Always expose a range of ports in docker compose for each service. Every service has
   its own port range. For details see `docker-compose.yml`.

### Testing

1. Go to docker folder: `cd docker`
2. Run: `docker-compose up`

## Tools

### TFF tools

- [Plan tool](https://github.com/JetBrains-Research/tensorflow-federated/blob/main/engine/cc/tools/plan_tool.cc) –
  Encodes/decodes TFF-formatted plans to/from JSON.
- [Checkpoint tool](https://github.com/JetBrains-Research/tensorflow-federated/blob/main/engine/cc/tools/checkpoint_tool.cc) –
  Encodes/decodes TFF-formatted checkpoints to/from JSON.
- [Aggregation tool](https://github.com/JetBrains-Research/tensorflow-federated/blob/main/engine/java/src/tool/org/jetbrains/tff/engine/AggregationTool.java) –
  Performs aggregation of TFF checkpoints by TFF plan.
