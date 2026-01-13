# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Build Commands

```bash
# Build all services (without tests)
./gradlew build -x test

# Build the Tool (CLI) fat JAR
./gradlew :tool:shadowJar

# Run all tests
./gradlew test

# Run a specific test
./gradlew :driver:server:test --tests "End2EndTest"
./gradlew :driver:server:test --tests "DriverTest"

# Run a single module's tests
./gradlew :executor:core:test
```

## Running Services

Services can be run either locally (dev environment) or via Docker:

```bash
# Start all services in Docker
docker-compose up --build

# Generate TLS certificates (required before running)
cd temporal && ./generate_certs.sh
```

### Docker Service Ports
- `50000` - Temporal gRPC (TLS)
- `50001` - Temporal HTTP API (TLS)
- `50003` - Artifact Storage
- `50004` - Driver
- `50005` - Assigner
- `50006` - Executor
- `50007` - Temporal UI (HTTPS)

### Local Development Ports (5500X)
Local services use port `5500X` where X matches the docker port `5000X`.

## Architecture

IFED is a federated computation platform. A **federated task** runs multiple **iterations**, where each iteration:

1. **Driver** orchestrates the task lifecycle via Temporal workflows
2. **Prepare** phase: Executor prepares agent state from server state
3. **Agent assignment**: Assigner assigns agents to iterations via Temporal search attributes
4. **Federate** phase: Agents compute locally using their datasets
5. **Aggregate** phase: Executor aggregates agent contributions
6. **Finalize** phase: Executor produces new server state

### Core Components

- **Driver** (`driver/`) - Temporal workflows (`FederatedTaskWorkflow`, `FederatedIterationWorkflow`) that orchestrate task execution
- **Assigner** (`assigner/`) - Matches agents to iterations, manages agent sessions via `AgentSessionWorkflow`
- **Executor** (`executor/`) - Temporal activities for init/prepare/aggregate/finalize operations
- **Engine** (`engine/`) - Computation backends (`ServerEngine`, `AgentEngine`)
  - `engine/kotlin/` - Kotlin DSL-based engine
  - `engine/tff/` - TensorFlow Federated engine via JNI
- **Agent** (`agent/`) - Client-side runtime and hive for spawning multiple agents
- **Tool** (`tool/`) - CLI for creating and running federated tasks (`ifed new`, `ifed run`)

### Temporal Workflow Structure

```
FederatedTaskWorkflow (driver)
  └── FederatedIterationWorkflow (per iteration)
        ├── extractAgentPlan activity
        ├── prepare activity
        ├── [wait for agent proposals/submissions]
        ├── aggregate activity
        └── finalize activity

AgentSessionWorkflow (assigner)
  └── assigns agents to matching iterations
```

### Module Organization

Modules form a tree; source files live only in leaf modules:
```
service/
  ├── api/http/src/   # HTTP API types
  ├── api/temporal/   # Temporal workflow interfaces
  ├── client/src/     # Client implementation
  ├── core/src/       # Workflow/activity implementations
  └── server/src/     # Server entry point
```

Package names follow the path from root: `org.jetbrains.ifed.{module.path}`

## Conventions

### Environment Configuration
- Each service has `config.{env-type}.env` files where env-type is `dev`, `docker`, or `prod`
- Services in docker communicate on internal network; local services communicate with external endpoints

### Temporal API Data Classes
Data classes for Temporal must have a default constructor filling all fields with defaults, but fields themselves cannot have default values.

### Gradle
Every `build.gradle.kts` must include:
```kotlin
id("buildsrc.convention.kotlin-jvm")
```

### Artifact Storage
Artifacts (plans, states) are stored in GCS or local filesystem. Use `ArtifactStorageSpec` to configure.
