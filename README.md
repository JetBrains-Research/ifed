# IFED Services

A platform for federated computations.

---
## Installation

### Getting the IFED Tool

```bash
# Install the latest version
curl -fsSL https://packages.jetbrains.team/files/p/fed/fedor/ifed/latest.txt | xargs -I {} curl -fsSL https://packages.jetbrains.team/files/p/fed/fedor/ifed/{}/install.sh | sh
```

### Upgrading the IFED Tool

To upgrade to the latest version:
```bash
ifed upgrade
```

To force a reinstall (even if already on the latest version):
```bash
ifed upgrade --force
```

### Using the IFED Tool

After installation, the `ifed` command will be available. The tool allows you to create and execute federated computation tasks.

#### Basic Usage

**Create a new task:**
```bash
ifed new my_task                     # creates a task with default type (kotlin)
```

**Execute a task:**
```bash
ifed run my_task
```

---

## Architecture

### Bird's Eye View

![Architecture Diagram](docs/images/arch.jpg)

#### Core Components

- **Driver** – starts tasks and iterations, drives the task lifecycle, and reports results to the data scientists host
- **Assigner** – assigns tasks to agents and maintains agent sessions during interactions
- **Executor** – executes operations on various engines (e.g., TFF): aggregates, prepares, finalizes
- **Engine** – abstraction layer over underlying computation engines (TFF, JSON, etc.)
- **Temporal** – distributed coordination service for workflow orchestration; dispatches workflows and activities
- **Artifact Storage** – stores artifacts (plans, states) produced by the executor and agents
- **Tool** – command-line interface for working with tasks: creating, waiting, monitoring, etc.

### Iteration Dataflow

![Iteration Dataflow](docs/images/dataflow.jpg)

---

## Development

### Quick Start with IntelliJ IDEA
1. Install Gradle, then run at the repo root:
   ```bash
   gradle wrapper
   ```

2. Build the Tool:
   ```bash
   ./gradlew :tool:shadowJar
   ```

3. Run all services in Docker:
   - Cleanup Docker containers: `Cleanup [docker]`
   - Execute all the services in docker: `All [docker]`

4. Create a task:
   ```bash
   java -jar tool/build/libs/tool-shadowJar-1.0.0-all.jar new .tmp/mytask
   ```

5. Run the task:
   ```bash
   java -jar tool/build/libs/tool-shadowJar-1.0.0-all.jar run .tmp/mytask --driver http://localhost:50004 --out .tmp/mytask/result.state
   ```
6. View the task result:
   ```bash
   java -jar tool/build/libs/tool-shadowJar-1.0.0-all.jar view .tmp/mytask .tmp/mytask/result.state
   ```

7. Access the Temporal UI:
   - Open [Temporal UI](https://localhost:50007) (HTTPS)
   - Your browser will show a security warning due to self-signed certificates
   - Accept the certificate to proceed

### Build

**Build all services (without tests):**
```bash
./gradlew build -x test
```
### Deploy

**Prerequisites:**
- Repository must have no uncommitted changes (deployment will fail otherwise)

**Deployment process:**
```bash
./tool/deploy.sh
```

This will:
1. Check for uncommitted changes and fail if any exist
2. Build the tool package with the current git SHA as version
3. Upload to `https://packages.jetbrains.team/files/p/fed/fedor/ifed/{git-sha}/`
4. Update `latest.txt` to point to the new version

The deployment uses git SHA (8 characters) as the version identifier, ensuring each build is uniquely identifiable.

### Conventions

#### Environment types
1. All the services that run in docker AND communicate inside the docker local network belong to the `docker` environment.
2. All the services that are built and run locally OR run from docker but communicate with external services belong to the `dev` environment.

![Dev/Docker topology scheme](docs/images/topology.jpg)

#### Environment Variables

1. All services **MUST** have environment configuration in the form of files `config.{env-type}.env`, where `env-type`
   is one of the following: `dev`, `docker`, `prod`.

#### Module Structure

1. **Modules form a tree; source files are placed in leaves only.**

   Example:
   ```
   ifed
   ├─ executor
   │  ├─ api
   │  │  └─ src
   │  ├─ core
   │  │  │  └─ src
   │  └─ server
   │     └─ src
   ```

2. **Package names are the same as the path to the folder from the root, prefixed by the project package prefix.**

   Example: `executor/service/api` classes have package `jetbrains.org.ifed.executor.service.api`

3. **Proto-messages always have package suffix `proto`.**

   Example: `jetbrains.org.ifed.executor.service.api.proto.AggregateRequest`

4. **Do not use packages in filesystem; use them only in file declarations.**

5. **Every `build.gradle.kts` file should include:**
   ```kotlin
   id("buildsrc.convention.kotlin-jvm")
   ```

#### Temporal API
1. Data classes for Temporal API MUST have a default constructor that fills all the fields with default values, but the fields themselves aren't allowed to have default values.

#### Docker

1. Dockerfiles are placed inside the project folder of the corresponding service.
2. The main port for every service is `8000` and described by PORT environment variable, if there is no special var for it.

#### Ports
1. Every service in docker container MUST expose port `8000` (and if needed others sequentially)
2. Every service in docker container MUST expose its ports to the host by number `5000X`
3. Every service running locally MUST listen on port `5500X` (`X` the same as in previous point)

### TLS/SSL Configuration

All services communicate with Temporal using TLS for security. The architecture uses:
- **nginx reverse proxy** for TLS termination
- **Self-signed certificates** for development (generated via `temporal/generate_certs.sh`)
- **TLS for all external connections**: Workers → Temporal, UI access, API access

**Certificate Locations:**
- `temporal/certs/ca.cert` - Certificate Authority
- `temporal/certs/cluster.pem` / `cluster.key` - Server certificate/key
- `temporal/certs/client.pem` / `client.key` - Client certificate/key

**Production Setup:**
Replace self-signed certificates in `temporal/certs/` with certificates from a trusted CA. The nginx proxy configuration in `temporal/nginx/nginx.conf` references these certificate paths.

**Ports:**
- `50000` - Temporal gRPC (TLS)
- `50001` - Temporal HTTP API (TLS)
- `50007` - Temporal UI (HTTPS)

### Testing

**Prerequisites:** Generate TLS certificates first (see Quick Start step 1)

1. Run `Infra [docker]` for external infrastructure services setup
2. Run `Agents [dev]` – for spawning two agents with [local configuration](agent/hive/populations) that will try to connect to Assigner
3. Run `Assigner [dev]` if you want to test a task assigning logic (requires: p. 1)
4. Run `Executor [dev]` if you want to test aggregation logic (requires: p. 1)
5. Run `Driver [dev]` if you want to test driver logic (requires: p. 1)

- [Temporal UI](https://localhost:50007) (HTTPS with self-signed certificate)

## Tools

### TFF Tools

**[Plan Tool](https://github.com/JetBrains-Research/tensorflow-federated/blob/main/engine/cc/tools/plan_tool.cc)** –
Encodes/decodes TFF-formatted plans to/from JSON.

**[Checkpoint Tool](https://github.com/JetBrains-Research/tensorflow-federated/blob/main/engine/cc/tools/checkpoint_tool.cc)** –
Encodes/decodes TFF-formatted states to/from JSON.

**[JNI Tool](https://github.com/JetBrains-Research/tensorflow-federated/blob/main/engine/java/src/tool/org/jetbrains/tff/engine/JniTool.java)** – Performs prepare/aggregation/finalize of TFF states by TFF plan.

### Agent Tools
**Agent Hive**
Provides an ability to run many local agents from many populations with many datasets
For command-line:
1. Build: ```./gradlew :agent:hive:shadowJar```
2. Prepare:
    ```
    java -jar ./agent/hive/build/libs/agent-hive-shadowJar-1.0.0-all.jar prepare 0.0.14 agent-bin
    ```
3. Start:
    ```
    export POPULATION_BASE_DIR="/Users/yuraaka/work/ifed/pop1"
    export SERVER_ENDPOINT="http://localhost:1234"
    java -jar ./agent/hive/build/libs/agent-hive-shadowJar-1.0.0-all.jar start agent-bin
    ```

## Tech Debt

- Artifacts encryption
- Artifacts compression
- Metrics
- Traces
- Setup [Temporal visibility](https://docs.temporal.io/self-hosted-guide/visibility)
- In Assigner API: auth/client token as JWT
- Agent auth with JWT + JB tokens (see legacy impl)
- Support local file and inplace for agent
- Handle cancels for tasks and assignments with proper cleanup
- Run-as-new for Iterations to allow bigger populations
- Make assign-to-submit timeout smarter (OR wait for a new agent protocol)
- Generate signed urls for GCS target artifacts
- Make DDoS protection: rate-limiting on assigner
- Create heartbeat callback for execution engine aggregate fun
- Test the case, when a client receives a non-zero state (current tests don't do it)
- Use GraalVM for all the service images
- [Replace JNI with WASM](https://jetbrains.team/blog/Using_Native_Libraries%2A_in_Java_Without_JNI%3A_The_GraalWasm_Approach) (currently block by TFF build fail)
- Calculate checksum of uploaded artifacts on the agent side and pass via a message
- Pass states to aggregate function as file paths, not as bytes
- Implement abort handling for the agent session: clean the agent state on it, send explicit unsubscribe signal to iteration workflow.
- Implement execution isolation on the server and agent side: spawn low-privilege process Isolator, which will run JVM and JNI
- Cleanup task work dir after completion
- Cache plans locally in executor
- Multi-level aggregation as in ODP
- Read state size filter from a task (not globally)
- In the artifact storage interface replace ByteString with InputStream/OutputStream
- Collect errors of execution from the agents and if they are the same from all (or majority) of agents -- fail the task
- Implement Http storage and use it in agents: server generates signed urls and passes to agents Http storage with these urls (Gcs should be removed from agents)
- Remove docker_tls.yaml in favor of config.docker.env
- Change Sequence to Flow in the aggregation/federate function
- Redesign ArtifactReadAccess/ArtifactWriteAccess: maybe through HttpStorage
- Implement Dataset API
