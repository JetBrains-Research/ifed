package org.jetbrains.ifed.assigner.client

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.api.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.jackson.*
import org.jetbrains.ifed.assigner.api.http.AssignerFleetApi
import org.jetbrains.ifed.assigner.api.http.FleetFilter
import org.jetbrains.ifed.assigner.api.http.FleetSnapshot
import org.jetbrains.ifed.common.serialize.durationModule
import org.jetbrains.ifed.common.serialize.jsonMapper
import org.slf4j.Logger
import org.slf4j.LoggerFactory

// Operator-facing fleet client: short timeouts, single attempt (no long-poll, no retry).
class AssignerFleetClient(
  private val endpoint: String,
  accessToken: String? = null,
) : AssignerFleetApi {
  companion object {
    private val log: Logger = LoggerFactory.getLogger(AssignerFleetClient::class.java)
  }

  // mutable so an auth wrapper can refresh it on 401 without rebuilding the client
  @Volatile
  var token: String? = accessToken

  private val client = HttpClient(CIO) {
    install(ContentNegotiation) {
      jackson {
        registerKotlinModule()
        registerModule(durationModule)
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
      }
    }

    install(HttpTimeout) {
      requestTimeoutMillis = 10_000
      connectTimeoutMillis = 5_000
      socketTimeoutMillis = 10_000
    }

    install(createClientPlugin("JbfAuth") {
      onRequest { request, _ ->
        token?.let { request.header(HttpHeaders.Authorization, "Bearer $it") }
      }
    })
  }

  override suspend fun browse(filter: FleetFilter, local: Boolean): FleetSnapshot {
    val url = URLBuilder("$endpoint/assigner/v2/fleet:browse").apply {
      if (local) parameters.append("local", "true")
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
    log.debug("GET {}", url)
    val response = client.get(url)
    if (!response.status.isSuccess()) {
      throw AssignerClientException(response.status, response.bodyAsText())
    }
    return response.body()
  }
}
