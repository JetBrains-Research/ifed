package org.jetbrains.ifed.tool

import kotlinx.coroutines.time.delay
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant

object Authenticator {
  // OAuth credentials for Google Device Flow.
  // These are "installed application" credentials which Google considers semi-public.
  // The client_secret for installed apps is not truly secret - it identifies the app but doesn't protect it.
  // Security comes from user consent in the browser and token storage on the device.
  // See: https://developers.google.com/identity/protocols/oauth2/limited-input-device
  private const val GOOGLE_CLIENT_ID = "291466669625-n7tsou4n40g5leqri9krc8av2d6oqhg3.apps.googleusercontent.com"
  private const val GOOGLE_CLIENT_SECRET = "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"

  internal fun credentialsFile(serverUrl: String): File {
    val digest = MessageDigest.getInstance("SHA-256")
      .digest(serverUrl.trimEnd('/').toByteArray(StandardCharsets.UTF_8))
      .joinToString("") { "%02x".format(it) }
    return File(System.getProperty("user.home"), ".ifed/credentials/$digest.json")
  }

  private val auth by lazy { AuthClient(GOOGLE_CLIENT_ID, GOOGLE_CLIENT_SECRET) }

  suspend fun getCredentials(serverUrl: String): Credentials {
    val file = credentialsFile(serverUrl)
    val existing = Credentials.load(file)
    if (existing != null) {
      if (!existing.isExpired()) {
        return existing
      }

      if (existing.refreshToken != null) {
        val refreshed = AuthClient(existing.clientId, existing.clientSecret).use {
          it.refresh(existing.refreshToken, existing.idToken)
        }
        refreshed.save(file)
        return refreshed
      }
    }

    return authenticate(serverUrl)
  }

  suspend fun forceReauthenticate(serverUrl: String): Credentials {
    return authenticate(serverUrl)
  }

  private suspend fun authenticate(serverUrl: String): Credentials {
    val deviceCodeResponse = auth.getDeviceCode()
    println()
    println("Authentication required, visit: ${deviceCodeResponse.verificationUrl}")
    println("And enter code: ${deviceCodeResponse.userCode}")
    println()
    val credentials = pollForTokens(deviceCodeResponse)
    credentials.save(credentialsFile(serverUrl))
    println("Authentication successful!")
    return credentials
  }

  private suspend fun pollForTokens(deviceCodeResponse: DeviceCodeResponse): Credentials {
    val expiresAt = Instant.now().plusSeconds(deviceCodeResponse.expiresIn)
    val interval = Duration.ofSeconds(deviceCodeResponse.interval)
    print("Waiting for authentication")
    while (Instant.now().isBefore(expiresAt)) {
      delay(interval)
      print(".")
      System.out.flush()
      when (val result = auth.getToken(deviceCodeResponse.deviceCode)) {
        is TokenResult.Success -> {
          println(" done!")
          return result.credentials
        }

        is TokenResult.Pending -> {}
        is TokenResult.SlowDown -> interval.plusSeconds(result.newInterval)
      }
    }

    println()
    throw RuntimeException("Authentication timed out. Please try again.")
  }
}
