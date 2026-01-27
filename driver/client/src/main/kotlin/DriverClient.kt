package org.jetbrains.ifed.driver.client

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.jackson.*
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.common.serialize.durationModule
import org.jetbrains.ifed.driver.api.http.ArtefactUploadResponse
import org.jetbrains.ifed.driver.api.http.DriverApi
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.FederatedTaskStatus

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
    return response.body<FederatedTaskStatus>()
  }

  override suspend fun getTaskStatus(taskId: String): FederatedTaskStatus {
    val response = client.get("$endpoint/driver/v1/tasks/$taskId")
    return response.body<FederatedTaskStatus>()
  }

  override suspend fun getStorageConfig(): ArtifactStorageSpec {
    val response = client.get("$endpoint/driver/v1/storage")
    return response.body<ArtifactStorageSpec>()
  }

  override suspend fun getUploads(names: List<String>): ArtefactUploadResponse {
    val response = client.get("$endpoint/driver/v1/uploads")
    return response.body<ArtefactUploadResponse>()
  }
}
