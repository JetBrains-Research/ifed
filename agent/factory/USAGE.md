# Agent Factory Usage

The `agent/factory` module provides a minimal interface for plugins to create and manage IFED agent runtimes.

## Quick Start

```kotlin
import org.jetbrains.ifed.agent.factory.*
import kotlinx.coroutines.runBlocking
import java.nio.file.Paths

fun main() = runBlocking {
  // Create agent configuration using DSL
  val config = agentConfig {
    serverEndpoint("http://localhost:50004")
    population("/my-population")
    cacheDir(Paths.get("/tmp/agent-cache"))

    // Add initial datasets
    dataset("training-data", listOf(
      mapOf("x" to 1.0, "y" to 2.0),
      mapOf("x" to 3.0, "y" to 4.0)
    ))
  }

  // Create and start the agent
  val agent = AgentFactory.create(config)
  agent.use {
    it.start()

    // Agent runs in background
    // Check status
    val status = it.status()
    println("Agent alive: ${status.alive}")

    // Stop when done
    it.stop()
  }
}
```

## Builder API

```kotlin
// Alternative configuration style
val config = AgentFactoryConfigBuilder()
  .serverEndpoint("http://localhost:50004")
  .population("/test")
  .cacheDir(Paths.get("/tmp/cache"))
  .dataset("my-dataset", listOf(
    mapOf("feature1" to 1.0, "feature2" to 2.0)
  ))
  .retryDelay(Duration.ofSeconds(5))
  .build()

val agent = AgentFactory.create(config)
```

## Direct Configuration

```kotlin
// Direct object construction
val config = AgentFactoryConfig(
  serverEndpoint = "http://localhost:50004",
  population = "/test",
  version = "1.0.0",
  cacheDir = Paths.get("/tmp/cache"),
  datasets = mapOf(
    "dataset1" to sequenceOf(mapOf("x" to 1.0)),
    "dataset2" to sequenceOf(mapOf("y" to 2.0))
  )
)

val agent = AgentFactory.create(config)
```

## Plugin Integration

For IntelliJ IDEA plugins:

```kotlin
import com.intellij.openapi.components.Service
import org.jetbrains.ifed.agent.factory.*
import kotlinx.coroutines.*

@Service
class IFedAgentService(private val scope: CoroutineScope) {
  private var agent: AgentPluginApi? = null

  fun startAgent(endpoint: String, cacheDir: Path) {
    scope.launch {
      val config = agentConfig {
        serverEndpoint(endpoint)
        population("/ide-plugin")
        cacheDir(cacheDir)
      }

      agent = AgentFactory.create(config).apply { start() }
    }
  }

  fun stopAgent() {
    scope.launch {
      agent?.stop()
      agent?.close()
      agent = null
    }
  }

  fun getStatus(): AgentStatus? = agent?.status()
}
```

## API Reference

### AgentPluginApi

Minimal interface for agent lifecycle management:

- `start()` - Starts the agent runtime (non-blocking)
- `status(): AgentStatus` - Returns current agent status
- `suspend stop(): AgentStatus` - Stops the agent gracefully (suspending)
- `close()` - Cleanup resources (implements AutoCloseable)

### AgentFactoryConfig

Configuration parameters:

- `serverEndpoint: String` - Assigner server URL (required)
- `population: String` - Agent population (default: "/")
- `version: String` - Agent version (default: project version from build)
- `cacheDir: Path` - Working directory for agent files (required)
- `datasets: Map<String, Sequence<Map<String, Any>>>` - Initial dataset records
- `retryDelay: Duration` - Delay between retries (default: 1 second)
- `storageOverride: ArtifactStorageSpec?` - Override artifact storage for testing

### AgentStatus

Status information:

- `pid: Long` - Process ID
- `output: String` - Recent output
- `exitCode: Int?` - Exit code if stopped
- `alive: Boolean` - Whether agent is running
