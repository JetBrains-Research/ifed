package org.jetbrains.ifed.assigner.client

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.jackson.*
import org.jetbrains.ifed.assigner.api.http.*
import org.jetbrains.ifed.common.serialize.durationModule

class AssignerClient(private val endpoint: String) : AssignerApi {
  private val client = HttpClient(CIO) {
    install(ContentNegotiation) {
      jackson {
        registerKotlinModule()
        registerModule(durationModule)
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
      }
    }
  }

  override suspend fun assign(request: AgentTaskRequest): AgentAssignment {
    val response = client.post("$endpoint/v2/assigner/task:request") {
      contentType(ContentType.Application.Json)
      setBody(request)
    }
    return response.body<AgentAssignment>()
  }

  override suspend fun propose(proposal: AgentProposal): AgentProposalDecision {
    val response = client.post("$endpoint/v2/assigner/task:propose") {
      contentType(ContentType.Application.Json)
      setBody(proposal)
    }
    return response.body<AgentProposalDecision>()
  }

  override suspend fun submit(result: AgentSubmission): Boolean {
    val response = client.post("$endpoint/v2/assigner/task:submit") {
      contentType(ContentType.Application.Json)
      setBody(result)
    }
    return response.status == HttpStatusCode.OK
  }
}
