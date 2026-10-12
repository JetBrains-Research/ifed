package org.jetbrains.ifed.tool

import kotlinx.coroutines.time.delay
import java.io.File
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant

object Authenticator {
  internal fun credentialsFile(serverUrl: String): File {
    val uri = URI.create(serverUrl.trimEnd('/'))
    require(uri.scheme in setOf("http", "https") && uri.host != null && uri.userInfo == null &&
      uri.query == null && uri.fragment == null) { "Invalid server URL: $serverUrl" }
    val digest = MessageDigest.getInstance("SHA-256")
      .digest(uri.toString().toByteArray(StandardCharsets.UTF_8))
      .joinToString("") { "%02x".format(it) }
    return File(System.getProperty("user.home"), ".ifed/credentials/$digest.json")
  }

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
    val config = LoginDiscoveryClient().use { it.fetch(serverUrl) }
    val credentials = AuthClient(config.clientId, config.clientSecret).use { auth ->
      authenticateWith(auth)
    }
    credentials.save(credentialsFile(serverUrl))
    println("Authentication successful!")
    return credentials
  }

  private suspend fun authenticateWith(auth: AuthClient): Credentials {
    val deviceCodeResponse = auth.getDeviceCode()
    println()
    println("Authentication required, visit: ${deviceCodeResponse.verificationUrl}")
    println("And enter code: ${deviceCodeResponse.userCode}")
    println()
    return pollForTokens(auth, deviceCodeResponse)
  }

  private suspend fun pollForTokens(auth: AuthClient, deviceCodeResponse: DeviceCodeResponse): Credentials {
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
