package org.jetbrains.ifed.assigner.service

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.jackson.*
import org.jetbrains.ifed.assigner.api.http.FleetFilter
import org.jetbrains.ifed.assigner.api.http.FleetSnapshot
import org.jetbrains.ifed.assigner.core.FleetPeerClient
import org.jetbrains.ifed.common.serialize.durationModule
import org.slf4j.LoggerFactory

class FleetPeerHttpClient : FleetPeerClient, AutoCloseable {
  companion object {
    private val log = LoggerFactory.getLogger(FleetPeerHttpClient::class.java)
  }

  private val client = HttpClient(CIO) {
    install(ContentNegotiation) {
      jackson {
        registerKotlinModule()
        registerModule(durationModule)
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
      }
    }
    install(HttpTimeout) {
      requestTimeoutMillis = 5000
      connectTimeoutMillis = 5000
      socketTimeoutMillis = 5000
    }
    engine { pipelining = false }
  }

  override suspend fun fetch(baseUrl: String, filter: FleetFilter): FleetSnapshot? = try {
    val url = URLBuilder("$baseUrl/assigner/v2/fleet:browse").apply {
      parameters.append("local", "true")
      filter.population?.let { parameters.append("population", it) }
      filter.version?.let { parameters.append("version", it) }
      filter.engine?.let { parameters.append("engine", it.name) }
      filter.engineVersion?.let { parameters.append("engineVersion", it.joinToString(",")) }
      filter.runtimeVersion?.let { parameters.append("runtimeVersion", it) }
      filter.gpu?.let { parameters.append("gpu", it.toString()) }
      filter.os?.let { parameters.append("os", it) }
      filter.arch?.let { parameters.append("arch", it) }
      filter.datasets?.forEach { parameters.append("dataset", it) }
      if (filter.describeAll) parameters.append("describeAll", "true")
    }.buildString()
    val response = client.get(url)
    if (!response.status.isSuccess()) {
      log.warn("Peer browse {} returned {}", baseUrl, response.status)
      null
    } else {
      response.body<FleetSnapshot>()
    }
  } catch (e: Exception) {
    log.warn("Peer browse {} failed: {}", baseUrl, e.message)
    null
  }

  override fun close() {
    client.close()
  }
}
