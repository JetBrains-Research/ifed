package org.jetbrains.ifed.assigner.service

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.jackson.jackson
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.assigner.api.http.*
import org.jetbrains.ifed.assigner.core.DependencySourceException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DependencySourceEndpointTest {
  @Test
  fun `unavailable dependency release returns a useful 503 without its cause`() = runBlocking {
    val assigner = object : AssignerApi {
      override suspend fun resolveDependencies(request: DependencyResolveRequest): DependencyResolveResponse =
        throw DependencySourceException("Native bridge release unavailable", IllegalStateException("private detail"))
      override suspend fun assign(request: AgentTaskRequest): AgentAssignment = error("unused")
      override suspend fun propose(proposal: AgentProposal): AgentProposalDecision = error("unused")
      override suspend fun submit(result: AgentSubmission): Boolean = error("unused")
      override suspend fun abort(batch: AgentAbortBatch) = error("unused")
      override suspend fun ingestLogs(batch: AgentLogBatch) = error("unused")
      override suspend fun browse(filter: FleetFilter, local: Boolean): FleetSnapshot = error("unused")
    }
    val server = embeddedServer(Netty, port = 0) {
      install(ContentNegotiation) { jackson() }
      routing { assignerRoutes(assigner) }
    }.start(wait = false)
    val client = HttpClient(CIO)
    try {
      val port = server.engine.resolvedConnectors().first().port
      val response = client.post("http://localhost:$port/assigner/v2/dependency:resolve") {
        contentType(ContentType.Application.Json)
        setBody("""{"os":"macos","arch":"aarch64","gpu":false,"libc":null,"requestedVersions":{"pytorch-agent-bridge":"7c4b0c80"}}""")
      }
      val body = response.bodyAsText()
      assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
      assertTrue(body.contains("Native bridge release unavailable"))
      assertFalse(body.contains("private detail"))
    } finally {
      client.close()
      server.stop(0, 0)
    }
  }
}
