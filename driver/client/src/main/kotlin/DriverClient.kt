package org.jetbrains.ifed.driver.client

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
import org.jetbrains.ifed.common.serialize.durationModule
import org.jetbrains.ifed.driver.api.http.AbortRequest
import org.jetbrains.ifed.driver.api.http.ArtifactUploadResponse
import org.jetbrains.ifed.driver.api.http.DriverApi
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.FederatedTaskStatus
import org.jetbrains.ifed.driver.api.http.RoundInputRequest
import org.jetbrains.ifed.driver.api.http.RoundStatusResponse

class DriverClient(
  private val endpoint: String
) : DriverApi {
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
        registerModule(durationModule)
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
      }
    }
  }

  override suspend fun createTask(task: FederatedTask): FederatedTaskStatus {
    val response = client.post("$endpoint/driver/v1/tasks") {
      applyAuth()
      contentType(ContentType.Application.Json)
      setBody(task)
    }
    return response.bodyOrThrow()
  }

  override suspend fun getTaskStatus(taskId: String): FederatedTaskStatus {
    val response = client.get("$endpoint/driver/v1/tasks/$taskId") {
      applyAuth()
    }
    return response.bodyOrThrow()
  }

  override suspend fun abortTask(taskId: String, force: Boolean): FederatedTaskStatus {
    val response = client.post("$endpoint/driver/v1/tasks/$taskId:cancel") {
      applyAuth()
      contentType(ContentType.Application.Json)
      setBody(AbortRequest(force))
    }
    return response.bodyOrThrow()
  }

  override suspend fun getUploads(targets: List<String>): ArtifactUploadResponse {
    val response = client.get("$endpoint/driver/v1/uploads") {
      applyAuth()
      targets.forEach { parameter("target", it) }
    }
    return response.bodyOrThrow()
  }

  override suspend fun submitRound(taskId: String, input: RoundInputRequest) {
    val response = client.post("$endpoint/driver/v1/tasks/$taskId/rounds") {
      applyAuth()
      contentType(ContentType.Application.Json)
      setBody(input)
    }
    if (!response.status.isSuccess()) {
      throw DriverClientException(
        response.request.url.toString(), response.request.method, response.status, response.bodyAsText(),
      )
    }
  }

  override suspend fun getRound(taskId: String, iteration: Long): RoundStatusResponse {
    val response = client.get("$endpoint/driver/v1/tasks/$taskId/rounds/$iteration") {
      applyAuth()
    }
    return response.bodyOrThrow()
  }

  override suspend fun completeTask(taskId: String): FederatedTaskStatus {
    val response = client.post("$endpoint/driver/v1/tasks/$taskId:complete") {
      applyAuth()
    }
    return response.bodyOrThrow()
  }

  private fun HttpRequestBuilder.applyAuth() {
    token?.let { header("Authorization", "Bearer $it") }
  }

  private suspend inline fun <reified T> HttpResponse.bodyOrThrow(): T {
    if (!status.isSuccess()) {
      val errorBody = bodyAsText()
      throw DriverClientException(request.url.toString(), request.method, status, errorBody)
    }
    return body()
  }
}

class DriverClientException(url: String, method: HttpMethod, val status: HttpStatusCode, errorBody: String) :
  Exception(buildErrorMessage(url, method, status, errorBody))

private fun buildErrorMessage(url: String, method: HttpMethod, status: HttpStatusCode, errorBody: String): String {
  val baseMessage = "Driver request failed: $method $url returned $status"
  return if (errorBody.isNotBlank()) {
    "$baseMessage\nResponse body: $errorBody"
  } else {
    "$baseMessage\nNo response body provided by server"
  }
}
