package org.jetbrains.ifed.assigner.client

import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.assigner.api.http.AuthAgentApi
import org.jetbrains.ifed.assigner.api.http.SessionTokens
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionTokenManagerTest {
  /** Records create/refresh calls and returns canned tokens (or throws) so the manager logic is tested in isolation. */
  private class FakeAuthAgentApi(
    val onCreate: (String) -> SessionTokens,
    val onRefresh: (String) -> SessionTokens = { error("unexpected refresh") },
  ) : AuthAgentApi {
    val calls = mutableListOf<Pair<String, String>>() // (op, bearer)
    override suspend fun createSession(jbaToken: String): SessionTokens {
      calls.add("create" to jbaToken); return onCreate(jbaToken)
    }
    override suspend fun refreshSession(refreshToken: String): SessionTokens {
      calls.add("refresh" to refreshToken); return onRefresh(refreshToken)
    }
  }

  private fun tokens(access: String, refresh: String, expiresIn: Long = 3600) =
    SessionTokens(access, refresh, expiresIn)

  @Test fun `bootstraps a session from the id token`() = runTest {
    val api = FakeAuthAgentApi(onCreate = { tokens("access-1", "refresh-1") })
    val manager = SessionTokenManager(api, { "id-token" }, now = { Instant.EPOCH })
    assertEquals("access-1", manager.currentAccessToken())
    assertEquals(listOf("create" to "id-token"), api.calls)
  }

  @Test fun `reuses the cached access token until close to expiry`() = runTest {
    var now = Instant.EPOCH
    val api = FakeAuthAgentApi(onCreate = { tokens("access-1", "refresh-1") })
    val manager = SessionTokenManager(api, { "id-token" }, now = { now })
    assertEquals("access-1", manager.currentAccessToken())
    now = now.plusSeconds(60) // well within the 3600s (minus 30s skew) window
    assertEquals("access-1", manager.currentAccessToken())
    assertEquals(1, api.calls.size) // no second exchange
  }

  @Test fun `refreshes with the refresh token once the access token nears expiry`() = runTest {
    var now = Instant.EPOCH
    val api = FakeAuthAgentApi(
      onCreate = { tokens("access-1", "refresh-1") },
      onRefresh = { tokens("access-2", "refresh-2") },
    )
    val manager = SessionTokenManager(api, { "id-token" }, now = { now })
    assertEquals("access-1", manager.currentAccessToken())
    now = now.plusSeconds(3600) // past expiry (minus skew)
    assertEquals("access-2", manager.currentAccessToken())
    assertEquals(listOf("create" to "id-token", "refresh" to "refresh-1"), api.calls)
  }

  @Test fun `onUnauthorized forces a refresh on the next call`() = runTest {
    val api = FakeAuthAgentApi(
      onCreate = { tokens("access-1", "refresh-1") },
      onRefresh = { tokens("access-2", "refresh-2") },
    )
    val manager = SessionTokenManager(api, { "id-token" }, now = { Instant.EPOCH })
    assertEquals("access-1", manager.currentAccessToken())
    manager.onUnauthorized()
    assertEquals("access-2", manager.currentAccessToken())
    assertEquals("refresh" to "refresh-1", api.calls[1])
  }

  @Test fun `falls back to a fresh id-token exchange when refresh fails`() = runTest {
    var now = Instant.EPOCH
    val api = FakeAuthAgentApi(
      onCreate = { tokens("access-fresh", "refresh-fresh") },
      onRefresh = { throw RuntimeException("expired") },
    )
    val manager = SessionTokenManager(api, { "id-token" }, now = { now })
    assertEquals("access-fresh", manager.currentAccessToken()) // initial create
    now = now.plusSeconds(3600)
    assertEquals("access-fresh", manager.currentAccessToken()) // refresh throws -> create again
    assertEquals(listOf("create", "refresh", "create"), api.calls.map { it.first })
  }

  @Test fun `returns null when no id token is available`() = runTest {
    val api = FakeAuthAgentApi(onCreate = { error("should not create without an id token") })
    val manager = SessionTokenManager(api, { null }, now = { Instant.EPOCH })
    assertNull(manager.currentAccessToken())
    assertTrue(api.calls.isEmpty()) // never reaches the auth API without an id token
  }
}
