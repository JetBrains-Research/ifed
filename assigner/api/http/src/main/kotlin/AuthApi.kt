package org.jetbrains.ifed.assigner.api.http

import org.jetbrains.ifed.common.std.NoArg

/** Tokens returned by the auth session endpoints (`/auth/v1/session:create`, `/auth/v1/session:refresh`). */
@NoArg
data class SessionTokens(
  val accessToken: String,
  val refreshToken: String,
  val expiresInSeconds: Long,
)

/**
 * Agent-facing auth API: exchanges a JetBrains-Account bearer token (id or OAuth access token) for a
 * short-lived ifed session token, and renews it via the refresh token. Implemented by the HTTP client
 * [org.jetbrains.ifed.assigner.client.AuthAgentClient]; the session lifecycle (caching + proactive/reactive
 * refresh) is layered on top by the client's SessionTokenManager. Mirrors [AssignerAgentApi].
 */
interface AuthAgentApi {
  suspend fun createSession(jbaToken: String): SessionTokens
  suspend fun refreshSession(refreshToken: String): SessionTokens
}
