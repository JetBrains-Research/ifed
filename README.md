# IFED Services

This is a platform for federated computations.

## Architecture
### Bird's eye view
![Architecture Diagram](docs/images/arch.jpg)

**Driver** – a service that starts tasks and iterations, drives the task lifecycle and reports the results to the data scientists host.

**Assigner** – a service that assigns tasks to agents and maintains the agent session during its interactions

**Executor** – a service that executes operations on the various engines (ex. TFF): aggregates, prepares, finalizes

**Engine** – an abstraction over the underlying computation engine (TFF, JSON, etc.)

**Temporal** – a distributed coordination service for workflow orchestration. Dispatches workflows and activities.

**Artifact storage** – a service that stores artifacts (plans, checkpoints) produced by the executor and agents.

**Tool** – a tool for working with tasks from the command-line: creating, waiting, monitoring, etc.

### Iteration dataflow
![Iteration Dataflow](docs/images/dataflow.jpg)

## Development

### Fast start with IntelliJ IDEA
1. Build project: `./gradlew build -x test`
2. Run all services in docker: run `AllServices [Docker]` configuration
3. Submit a task and wait:
   ```bash
    java -jar tool/build/libs/tool-shadowJar-1.0.0-all.jar \
      start tool/data/task.json \
      --plan tool/data/plan.pb \
      --init tool/data/init.ckpt \
      --dump /tmp/ifed-res.pb \
      --docker \
      --wait
   ```
4. Check results (see Checkpoint tool):
   ```bash
   checkpoint_tool parse /tmp/ifed-res.pb
   ```
OR simply run `DriverTest`

### Build

- **Build all services (without running tests):**
  ```bash
  ./gradlew build -x test
  ```

- **Build and run all tests:**
  ```bash
  ./gradlew build
  ```

### Conventions

#### Environment types
1. All the services that run in docker AND communicate inside the docker local network belong to the `docker` environment.
2. All the services that are built and run locally OR run from docker but communicate with external services belong to the `dev` environment.

![Dev/Docker topology scheme](docs/images/topology.jpg)

#### Environment Variables

1. All topics **MUST** start with `TOPIC_<service_name>` prefix. This allows creating them uniformly in docker compose.
2. All subscription names **MUST** be created with the same names as their topics.
3. All services **MUST** have environment configuration in the form of files `config.{env-type}.env`, where `env-type`
   is one of the following: `dev`, `test`, `prod`.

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

### Testing

1. Run `Infrastructure [Docker]` for external infrastructure services setup
2. Run `AgentHive [Dev]` – for spawning two agents with [local configuration](agent/hive/populations) that will try to connect to Assigner
3. Run `Assigner [Dev]` if you want to test a task assigning logic (requires: p. 1)
4. Run `Executor [Dev]` if you want to test aggregation logic (requires: p. 1)
5. Run `Driver [Dev]` if you want to test driver logic (requires: p. 1)

- [Temporal UI](http://localhost:50007)

## Tools

### TFF Tools

**[Plan Tool](https://github.com/JetBrains-Research/tensorflow-federated/blob/main/engine/cc/tools/plan_tool.cc)** –
Encodes/decodes TFF-formatted plans to/from JSON.

**[Checkpoint Tool](https://github.com/JetBrains-Research/tensorflow-federated/blob/main/engine/cc/tools/checkpoint_tool.cc)** –
Encodes/decodes TFF-formatted checkpoints to/from JSON.

**[JNI Tool](https://github.com/JetBrains-Research/tensorflow-federated/blob/main/engine/java/src/tool/org/jetbrains/tff/engine/JniTool.java)** – Performs prepare/aggregation/finalize of TFF checkpoints by TFF plan.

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
- Workaround hardcoded infix in the target checkpoint path
- Handle cancels for tasks and assignments with proper cleanup
- Run-as-new for Iterations to allow bigger populations
- Replace mockito with mockk
- Make assign-to-submit timeout smarter (OR wait for a new agent protocol)
- Support SSL for Temporal
- Generate signed urls for GCS target artifacts
- Make DDoS protection: malicious agent starts AgentSessionWorkflow infinite times
- Encrypted encode for ArtifactStorageSpec while giving it to the client
- Create heartbeat callback for execution engine aggregate fun
- Test the case, when a client receives a non-zero checkpoint (current tests don't do it)
- Use GraalVM for all the service images
- [Replace JNI with WASM](https://jetbrains.team/blog/Using_Native_Libraries%2A_in_Java_Without_JNI%3A_The_GraalWasm_Approach)
- Calculate checksum of uploaded artifacts on the agent side and pass via a message
- Pass checkpoints to aggregate function as file paths, not as bytes
