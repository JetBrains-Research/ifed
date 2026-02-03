package org.jetbrains.ifed.tool

object Authenticator {
  // OAuth credentials for Google Device Flow.
  // These are "installed application" credentials which Google considers semi-public.
  // The client_secret for installed apps is not truly secret - it identifies the app but doesn't protect it.
  // Security comes from user consent in the browser and token storage on the device.
  // See: https://developers.google.com/identity/protocols/oauth2/limited-input-device
  private const val GOOGLE_CLIENT_ID = "291466669625-n7tsou4n40g5leqri9krc8av2d6oqhg3.apps.googleusercontent.com"
  private const val GOOGLE_CLIENT_SECRET = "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"

  private val authClient = AuthClient(GOOGLE_CLIENT_ID, GOOGLE_CLIENT_SECRET)

  suspend fun ensureAuthenticated(): Credentials {
    val existing = CredentialStore.load()

    if (existing != null && !existing.isExpired()) {
      return existing
    }

    if (existing != null && existing.isExpired() && existing.refreshToken != null) {
      val refreshed = authClient.refreshToken(existing.refreshToken)
      if (refreshed != null) {
        CredentialStore.save(refreshed)
        return refreshed
      }
      println("Token refresh failed. Please re-authenticate.")
    } else if (existing?.isExpired() == true) {
      println("Credentials expired. Please re-authenticate.")
    } else {
      println("Authentication required.")
    }

    return authenticate()
  }

  private suspend fun authenticate(): Credentials {
    val deviceCodeResponse = authClient.getDeviceCode()

    println()
    println("To authenticate, visit: ${deviceCodeResponse.verificationUri}")
    println("And enter code: ${deviceCodeResponse.userCode}")
    println()

    val credentials = authClient.pollForTokens(deviceCodeResponse)
      ?: throw RuntimeException("Authentication failed or timed out")

    CredentialStore.save(credentials)
    println("Authentication successful!")
    return credentials
  }

  fun logout() {
    CredentialStore.clear()
    println("Logged out successfully.")
  }
}
