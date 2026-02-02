package org.jetbrains.ifed.driver.client

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.jackson.*
import org.jetbrains.ifed.common.serialize.durationModule
import org.jetbrains.ifed.driver.api.http.ArtifactUploadResponse
import org.jetbrains.ifed.driver.api.http.DriverApi
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.FederatedTaskStatus
import org.jetbrains.ifed.driver.api.http.OAuthConfig

class DriverClient(private val endpoint: String) : DriverApi {
  private val client = HttpClient(CIO) {
    install(ContentNegotiation) {
      jackson {
        registerKotlinModule()
        registerModule(durationModule)
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
      }
    }
  }

  override suspend fun createTask(task: FederatedTask): FederatedTaskStatus {
    val response = client.post("$endpoint/driver/v1/tasks") {
      contentType(ContentType.Application.Json)
      setBody(task)
    }
    return response.bodyOrThrow()
  }

  override suspend fun getTaskStatus(taskId: String): FederatedTaskStatus {
    val response = client.get("$endpoint/driver/v1/tasks/$taskId")
    return response.bodyOrThrow()
  }

  override suspend fun getUploads(targets: List<String>): ArtifactUploadResponse {
    val response = client.get("$endpoint/driver/v1/uploads") {
      targets.forEach { parameter("target", it) }
    }
    return response.bodyOrThrow()
  }

  suspend fun getOAuthConfig(): OAuthConfig {
    val response = client.get("$endpoint/driver/v1/oauth/config")
    return response.bodyOrThrow()
  }

  private suspend inline fun <reified T> HttpResponse.bodyOrThrow(): T {
    if (!status.isSuccess()) {
      val errorBody = bodyAsText()
      throw DriverClientException(request.url.toString(), request.method, status, errorBody)
    }
    return body()
  }
}

class DriverClientException(
  val url: String,
  val method: HttpMethod,
  val status: HttpStatusCode,
  val errorBody: String
) : Exception(buildErrorMessage(url, method, status, errorBody))

private fun buildErrorMessage(url: String, method: HttpMethod, status: HttpStatusCode, errorBody: String): String {
  val baseMessage = "Driver request failed: $method $url returned $status"
  return if (errorBody.isNotBlank()) {
    "$baseMessage\nResponse body: $errorBody"
  } else {
    "$baseMessage\nNo response body provided by server"
  }
}
