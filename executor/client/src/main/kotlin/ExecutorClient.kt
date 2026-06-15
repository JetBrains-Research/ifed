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
import org.jetbrains.ifed.executor.api.ExecutorApi

class ExecutorClient(
  private val endpoint: String
) : ExecutorApi, AutoCloseable {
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
  override suspend fun catalog(): Catalog {
    val url = "$endpoint/executor/v1/catalog"
    val response = try {
      client.get(url) { applyAuth() }
    } catch (e: Exception) {
      throw ExecutorClientException("Request to $url failed: ${e.message}", e)
    }
    return response.bodyOrThrow(url)
  }

  override fun close() = client.close()

  private fun HttpRequestBuilder.applyAuth() {
    token?.let { header("Authorization", "Bearer $it") }
  }

  private suspend inline fun <reified T> HttpResponse.bodyOrThrow(url: String): T {
    if (!status.isSuccess()) {
      val errorBody = bodyAsText()
      throw ExecutorClientException(
        "Executor request failed: ${request.method} $url returned $status" +
          if (errorBody.isNotBlank()) "\nResponse body: $errorBody" else "\nNo response body provided by server",
        status = status,
      )
    }
    return try {
      body()
    } catch (e: Exception) {
      throw ExecutorClientException("Failed to parse response from $url: ${e.message}", e)
    }
  }
}

class ExecutorClientException(
  message: String,
  cause: Throwable? = null,
  val status: HttpStatusCode? = null,
) : Exception(message, cause)
