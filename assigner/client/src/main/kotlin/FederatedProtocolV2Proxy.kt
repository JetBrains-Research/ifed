package org.jetbrains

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

class FederatedProtocolV2Proxy(private val endpoint: String) : FederatedProtocolV2 {
  private val client = HttpClient(CIO) {
    install(ContentNegotiation) {
      jackson {
        registerKotlinModule()
        registerModule(durationModule)
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)
      }
    }
  }

  override suspend fun assign(request: AgentRequest): AgentSession {
    val response = client.post("$endpoint/v2/assigner/task:request") {
      contentType(ContentType.Application.Json)
      setBody(request)
    }
    return response.body<AgentSession>()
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
