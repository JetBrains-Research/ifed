package org.jetbrains.ifed.tool

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.module.kotlin.readValue
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import java.io.Closeable

data class LoginDiscovery(
  val provider: String,
  val clientId: String,
  val clientSecret: String,
)

class LoginDiscoveryClient : Closeable {
  private val client = HttpClient(CIO) { engine { requestTimeout = 30000 } }
  private val mapper = ObjectMapper()
    .registerKotlinModule()
    .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

  suspend fun fetch(serverUrl: String): LoginDiscovery {
    val response = client.get("${serverUrl.trimEnd('/')}/.well-known/ifed-login")
    require(response.status.isSuccess()) {
      "Login discovery failed for $serverUrl (HTTP ${response.status.value}); check that the server enables CLI login"
    }
    val config = mapper.readValue<LoginDiscovery>(response.bodyAsText())
    require(config.provider == "google_device") { "Unsupported login provider: ${config.provider}" }
    require(config.clientId.isNotBlank() && config.clientSecret.isNotBlank()) {
      "Server login configuration is incomplete"
    }
    return config
  }

  override fun close() = client.close()
}
