package org.jetbrains.ifed.assigner.client

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.ktor.client.*
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.jackson.*
import io.ktor.utils.io.*
import kotlinx.coroutines.test.runTest
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionTokenManagerTest {
  private data class Call(val path: String, val authorization: String?)

  private fun sessionJson(access: String, refresh: String, expiresIn: Long) =
    """{"accessToken":"$access","refreshToken":"$refresh","expiresInSeconds":$expiresIn}"""

  /** Builds a manager whose HTTP client is backed by [handler] (a MockEngine), recording every call. */
  private fun managerWith(
    idToken: String? = "id-token",
    clock: () -> Instant,
    handler: MockRequestHandleScope.(request: HttpRequestData, calls: MutableList<Call>) -> HttpResponseData,
  ): Pair<SessionTokenManager, MutableList<Call>> {
    val calls = mutableListOf<Call>()
    val engine = MockEngine { request ->
      calls.add(Call(request.url.encodedPath, request.headers[HttpHeaders.Authorization]))
      handler(request, calls)
    }
    val client = HttpClient(engine) {
      install(ContentNegotiation) {
        jackson {
          registerKotlinModule()
          configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        }
      }
    }
    val manager = SessionTokenManager("http://assigner", { idToken }, clock, client)
    return manager to calls
  }

  private fun MockRequestHandleScope.ok(body: String) =
    respond(body, HttpStatusCode.OK, headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))

  @Test fun `bootstraps a session from the id token`() = runTest {
    val (manager, calls) = managerWith(clock = { Instant.EPOCH }) { _, _ ->
      ok(sessionJson("access-1", "refresh-1", 3600))
    }
    assertEquals("access-1", manager.currentAccessToken())
    assertEquals(1, calls.size)
    assertEquals("/session/v1/create", calls[0].path)
    assertEquals("Bearer id-token", calls[0].authorization)
  }

  @Test fun `reuses the cached access token until close to expiry`() = runTest {
    var now = Instant.EPOCH
    val (manager, calls) = managerWith(clock = { now }) { _, _ -> ok(sessionJson("access-1", "refresh-1", 3600)) }
    assertEquals("access-1", manager.currentAccessToken())
    now = now.plusSeconds(60) // well within the 3600s (minus 30s skew) window
    assertEquals("access-1", manager.currentAccessToken())
    assertEquals(1, calls.size) // no second exchange
  }

  @Test fun `refreshes with the refresh token once the access token nears expiry`() = runTest {
    var now = Instant.EPOCH
    val (manager, calls) = managerWith(clock = { now }) { request, _ ->
      if (request.url.encodedPath.endsWith("create")) ok(sessionJson("access-1", "refresh-1", 3600))
      else ok(sessionJson("access-2", "refresh-2", 3600))
    }
    assertEquals("access-1", manager.currentAccessToken())
    now = now.plusSeconds(3600) // past expiry (minus skew)
    assertEquals("access-2", manager.currentAccessToken())
    assertEquals(2, calls.size)
    assertEquals("/session/v1/refresh", calls[1].path)
    assertEquals("Bearer refresh-1", calls[1].authorization)
  }

  @Test fun `onUnauthorized forces a refresh on the next call`() = runTest {
    val (manager, calls) = managerWith(clock = { Instant.EPOCH }) { request, _ ->
      if (request.url.encodedPath.endsWith("create")) ok(sessionJson("access-1", "refresh-1", 3600))
      else ok(sessionJson("access-2", "refresh-2", 3600))
    }
    assertEquals("access-1", manager.currentAccessToken())
    manager.onUnauthorized()
    assertEquals("access-2", manager.currentAccessToken())
    assertEquals("/session/v1/refresh", calls[1].path)
  }

  @Test fun `falls back to a fresh id-token exchange when refresh fails`() = runTest {
    var now = Instant.EPOCH
    val (manager, calls) = managerWith(clock = { now }) { request, _ ->
      when {
        request.url.encodedPath.endsWith("refresh") ->
          respond("expired", HttpStatusCode.Unauthorized)
        else -> ok(sessionJson("access-fresh", "refresh-fresh", 3600))
      }
    }
    assertEquals("access-fresh", manager.currentAccessToken()) // initial create
    now = now.plusSeconds(3600)
    assertEquals("access-fresh", manager.currentAccessToken()) // refresh 401 -> create again
    val paths = calls.map { it.path }
    assertEquals(listOf("/session/v1/create", "/session/v1/refresh", "/session/v1/create"), paths)
  }

  @Test fun `returns null when no id token is available`() = runTest {
    val (manager, calls) = managerWith(idToken = null, clock = { Instant.EPOCH }) { _, _ ->
      ok(sessionJson("unused", "unused", 3600))
    }
    assertNull(manager.currentAccessToken())
    assertTrue(calls.isEmpty()) // never reaches the session endpoint without an id token
  }
}
