package org.jetbrains.ifed.agent.factory

import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import java.nio.file.Path
import java.time.Duration

class AgentFactoryConfigBuilder {
  private var serverEndpoint: String? = null
  private var population: String = "/"
  private var version: String = Version.value
  private var cacheDir: Path? = null
  private val datasets = mutableMapOf<String, Sequence<Map<String, Any>>>()
  private var retryDelay: Duration = Duration.ofSeconds(1)
  private var storageOverride: ArtifactStorageSpec? = null

  fun serverEndpoint(endpoint: String) = apply {
    this.serverEndpoint = endpoint
  }

  fun population(population: String) = apply {
    this.population = population
  }

  fun version(version: String) = apply {
    this.version = version
  }

  fun cacheDir(dir: Path) = apply {
    this.cacheDir = dir
  }

  fun dataset(name: String, records: Sequence<Map<String, Any>>) = apply {
    this.datasets[name] = records
  }

  fun dataset(name: String, records: List<Map<String, Any>>) = apply {
    this.datasets[name] = records.asSequence()
  }

  fun retryDelay(delay: Duration) = apply {
    this.retryDelay = delay
  }

  fun storageOverride(spec: ArtifactStorageSpec?) = apply {
    this.storageOverride = spec
  }

  fun build(): AgentFactoryConfig {
    val endpoint = serverEndpoint ?: throw IllegalStateException("serverEndpoint is required")
    val cache = cacheDir ?: throw IllegalStateException("cacheDir is required")

    return AgentFactoryConfig(
      serverEndpoint = endpoint,
      population = population,
      version = version,
      cacheDir = cache,
      datasets = datasets,
      retryDelay = retryDelay,
      storageOverride = storageOverride
    )
  }
}

fun agentConfig(block: AgentFactoryConfigBuilder.() -> Unit): AgentFactoryConfig {
  return AgentFactoryConfigBuilder().apply(block).build()
}
