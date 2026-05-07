package org.jetbrains.ifed.executor.client

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.jackson.*
import org.jetbrains.ifed.executor.api.Catalog

class ExecutorClient(
  private val endpoint: String
) : AutoCloseable {
  @Volatile
  var token: String? = null

  private val client = HttpClient(CIO) {
    install(HttpTimeout) {
      requestTimeoutMillis = 30_000
      connectTimeoutMillis = 30_000
    }
    install(ContentNegotiation) {
      jackson {
        registerKotlinModule()
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
      }
    }
  }

  /** Fetches the server's allowed-package catalog. Not cached. */
  suspend fun catalog(): Catalog {
    val url = "$endpoint/executor/v1/catalog"
    val response = try {
      client.get(url) {
        token?.let { header("Authorization", "Bearer $it") }
      }
    } catch (e: Exception) {
      throw CatalogFetchException("Failed to connect to $url: ${e.message}", e)
    }
    if (!response.status.isSuccess()) {
      val body = runCatching { response.bodyAsText() }.getOrDefault("")
      throw CatalogFetchException(
        "Catalog request failed: GET $url returned ${response.status}" +
          if (body.isNotBlank()) "\nResponse body: $body" else ""
      )
    }
    return try {
      response.body<Catalog>()
    } catch (e: Exception) {
      throw CatalogFetchException("Failed to parse catalog from $url: ${e.message}", e)
    }
  }

  override fun close() {
    client.close()
  }
}

class CatalogFetchException(message: String, cause: Throwable? = null) : Exception(message, cause)
