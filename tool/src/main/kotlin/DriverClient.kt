package org.jetbrains.ifed.tool

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.jackson.*
import org.jetbrains.ifed.common.server.durationModule
import org.jetbrains.ifed.driver.api.FederatedTask
import org.jetbrains.ifed.driver.api.FederatedTaskStatus

class DriverClient(private val endpoint: String) {
  private val client = HttpClient(CIO) {
    install(ContentNegotiation) {
      jackson {
        registerKotlinModule()
        registerModule(durationModule)
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)
      }
    }
  }

  suspend fun postTask(task: FederatedTask): FederatedTaskStatus {
    val response = client.post("$endpoint/driver/v1/tasks") {
      contentType(ContentType.Application.Json)
      setBody(task)
    }

    return response.body<FederatedTaskStatus>()
  }

  suspend fun getTaskStatus(taskId: String): FederatedTaskStatus {
    val response = client.get("$endpoint/driver/v1/tasks/$taskId")
    return response.body<FederatedTaskStatus>()
  }
}
