# IFED Services

This is a platform for federated computations.

## Architecture

![Description](docs/images/arch.jpg)

## Development

### Build

- Build all services: `./gradlew build -x test`
- Build and run all tests: `./gradlew build`

### Conventions

- All the topics MUST start with `TOPIC_<service_name>` prefix. It allows creating them uniformly in docker compose.
- All subscription names MUST be created on top of the topic name: `TOPIC_<service_name>_sub`
- All the services MUST have environment configuration in form of the files `config.{env-type}.env`, where `env-type` is
  one of the following: `dev`, `test`, `prod`.
- Dockerfiles are placed inside a project folder.
- Always expose a range of ports in docker compose for each service. Every service has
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
