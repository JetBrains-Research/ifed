package org.jetbrains.ifed.assigner.client

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.ktor.client.*
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.jackson.*
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AuthAgentClientTest {
  private data class Call(val path: String, val authorization: String?)

  private fun clientWith(
    calls: MutableList<Call>,
    handler: MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
  ): AuthAgentClient {
    val engine = MockEngine { request ->
      calls.add(Call(request.url.encodedPath, request.headers[HttpHeaders.Authorization]))
      handler(request)
    }
    val http = HttpClient(engine) {
      install(ContentNegotiation) {
        jackson {
          registerKotlinModule()
          configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        }
      }
    }
    return AuthAgentClient("http://auth", http)
  }

  private fun MockRequestHandleScope.okJson(body: String) =
    respond(body, HttpStatusCode.OK, headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))

  @Test fun `createSession posts the JBA token and parses the response`() = runTest {
    val calls = mutableListOf<Call>()
    val client = clientWith(calls) { okJson("""{"accessToken":"a","refreshToken":"r","expiresInSeconds":3600}""") }
    val tokens = client.createSession("jba-token")
    assertEquals("a", tokens.accessToken)
    assertEquals("r", tokens.refreshToken)
    assertEquals(3600, tokens.expiresInSeconds)
    assertEquals("/auth/v1/session:create", calls.single().path)
    assertEquals("Bearer jba-token", calls.single().authorization)
  }

  @Test fun `refreshSession hits the refresh endpoint with the refresh token`() = runTest {
    val calls = mutableListOf<Call>()
    val client = clientWith(calls) { okJson("""{"accessToken":"a2","refreshToken":"r2","expiresInSeconds":3600}""") }
    val tokens = client.refreshSession("refresh-token")
    assertEquals("a2", tokens.accessToken)
    assertEquals("/auth/v1/session:refresh", calls.single().path)
    assertEquals("Bearer refresh-token", calls.single().authorization)
  }

  @Test fun `non-success response throws AssignerClientException`() = runTest {
    val calls = mutableListOf<Call>()
    val client = clientWith(calls) { respond("Invalid token", HttpStatusCode.Unauthorized) }
    val ex = assertFailsWith<AssignerClientException> { client.createSession("bad") }
    assertEquals(HttpStatusCode.Unauthorized, ex.status)
  }
}
