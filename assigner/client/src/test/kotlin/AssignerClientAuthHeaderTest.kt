package org.jetbrains.ifed.assigner.client

import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.assigner.api.http.AgentLogBatch
import org.jetbrains.ifed.assigner.api.http.AgentLogEntry
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Log ingest authenticates with a GCP API key, while every other call uses the session credential the
 * `JbfAuth` plugin supplies. Both landing on one request left two `Authorization` headers, and the
 * gateway then rejected the key with `401 Invalid API key` — so log sharing could never authenticate
 * from an agent that also had a session token.
 */
class AssignerClientAuthHeaderTest {

  private val batch = AgentLogBatch(
    agentId = "agent-1",
    taskId = "task-1",
    population = "/test",
    iterationId = "iter-1",
    entries = listOf(AgentLogEntry(level = "DEBUG", message = "hello", loggerName = "test", timestamp = 1L)),
  )

  private fun capturing(headers: MutableList<List<String>>) = MockEngine { request ->
    headers.add(request.headers.getAll(HttpHeaders.Authorization) ?: emptyList())
    respond("", HttpStatusCode.OK)
  }

  @Test
  fun `log ingest sends only the api key, not the session token`() = runTest {
    val seen = mutableListOf<List<String>>()
    val client = AssignerClient(
      endpoint = "http://assigner",
      logApiKey = "AIzaTESTKEY",
      tokenProvider = { "session-token" },
      engine = capturing(seen),
    )

    client.ingestLogs(batch)

    assertEquals(listOf(listOf("Bearer AIzaTESTKEY")), seen)
  }

  @Test
  fun `without an api key the session token is still applied`() = runTest {
    val seen = mutableListOf<List<String>>()
    val client = AssignerClient(
      endpoint = "http://assigner",
      tokenProvider = { "session-token" },
      engine = capturing(seen),
    )

    client.ingestLogs(batch)

    assertEquals(listOf(listOf("Bearer session-token")), seen)
  }
}
