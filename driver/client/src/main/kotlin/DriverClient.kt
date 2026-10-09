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
import org.jetbrains.ifed.driver.api.http.FederatedIterationSpec
import org.jetbrains.ifed.driver.api.http.FederatedIterationStatus
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.FederatedTaskAttachment
import org.jetbrains.ifed.driver.api.http.FederatedTaskStatus
import org.jetbrains.ifed.driver.api.http.FinishRequest
import org.jetbrains.ifed.driver.api.http.IDEMPOTENCY_KEY_HEADER
import org.jetbrains.ifed.driver.api.http.IterationConflictException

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

  override suspend fun createTask(task: FederatedTask, idempotencyKey: String?): FederatedTaskStatus {
    val response = client.post("$endpoint/driver/v1/tasks") {
      applyAuth()
      contentType(ContentType.Application.Json)
      if (idempotencyKey != null) header(IDEMPOTENCY_KEY_HEADER, idempotencyKey)
      setBody(task)
    }
    return response.bodyOrThrow()
  }

  override suspend fun validateTask(task: FederatedTask) {
    val response = client.post("$endpoint/driver/v1/tasks:validate") {
      applyAuth()
      contentType(ContentType.Application.Json)
      setBody(task)
    }
    if (!response.status.isSuccess()) {
      throw DriverClientException(
        response.request.url.toString(), response.request.method, response.status, response.bodyAsText(),
      )
    }
  }

  override suspend fun getTaskAttachment(taskId: String): FederatedTaskAttachment {
    val response = client.get("$endpoint/driver/v1/tasks/$taskId/attachment") { applyAuth() }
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

  override suspend fun finishTask(taskId: String, afterIteration: Long): FederatedTaskStatus {
    val response = client.post("$endpoint/driver/v1/tasks/$taskId:finish") {
      applyAuth()
      contentType(ContentType.Application.Json)
      setBody(FinishRequest(afterIteration))
    }
    if (response.status == HttpStatusCode.Conflict) throw IterationConflictException(response.bodyAsText())
    return response.bodyOrThrow()
  }

  override suspend fun createIteration(taskId: String, spec: FederatedIterationSpec): FederatedIterationStatus {
    val response = client.post("$endpoint/driver/v1/tasks/$taskId/iterations") {
      applyAuth()
      contentType(ContentType.Application.Json)
      setBody(spec)
    }
    if (response.status == HttpStatusCode.Conflict) throw IterationConflictException(response.bodyAsText())
    return response.bodyOrThrow()
  }

  override suspend fun listIterations(taskId: String, from: Long, limit: Int): List<FederatedIterationStatus> {
    val response = client.get("$endpoint/driver/v1/tasks/$taskId/iterations") {
      applyAuth()
      parameter("from", from)
      parameter("limit", limit)
    }
    return response.bodyOrThrow()
  }

  override suspend fun getIteration(taskId: String, iterationNumber: Long): FederatedIterationStatus {
    val response = client.get("$endpoint/driver/v1/tasks/$taskId/iterations/$iterationNumber") {
      applyAuth()
    }
    return response.bodyOrThrow()
  }

  override suspend fun cancelIteration(taskId: String, iterationNumber: Long): FederatedIterationStatus {
    val response = client.post("$endpoint/driver/v1/tasks/$taskId/iterations/$iterationNumber:cancel") {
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
