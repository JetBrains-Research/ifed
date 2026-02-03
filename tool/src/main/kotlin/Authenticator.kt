package org.jetbrains.ifed.tool

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.delay
import java.time.Instant

object Authenticator {
  private val objectMapper = ObjectMapper().registerKotlinModule()

  // OAuth credentials for Google Device Flow.
  // These are "installed application" credentials which Google considers semi-public.
  // The client_secret for installed apps is not truly secret - it identifies the app but doesn't protect it.
  // Security comes from user consent in the browser and token storage on the device.
  // See: https://developers.google.com/identity/protocols/oauth2/limited-input-device
  private const val GOOGLE_CLIENT_ID = "291466669625-n7tsou4n40g5leqri9krc8av2d6oqhg3.apps.googleusercontent.com"
  private const val GOOGLE_CLIENT_SECRET = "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"

  suspend fun ensureAuthenticated(driverEndpoint: String): Credentials? {
    val existing = CredentialStore.find(driverEndpoint)
    if (existing != null && !existing.isExpired()) {
      return existing
    }

    if (existing?.isExpired() == true) {
      println("Credentials expired. Please re-authenticate.")
    } else {
      println("Authentication required.")
    }

    return authenticate(driverEndpoint)
  }

  private suspend fun authenticate(driverEndpoint: String): Credentials {
    val httpClient = HttpClient(CIO) {
      engine {
        requestTimeout = 30000
      }
    }

    httpClient.use { client ->
      val deviceCodeResponse = requestDeviceCode(client)

      println()
      println("To authenticate, visit: ${deviceCodeResponse.verificationUri}")
      println("And enter code: ${deviceCodeResponse.userCode}")
      println()

      val credentials = pollForTokens(client, deviceCodeResponse)
        ?: throw RuntimeException("Authentication failed or timed out")

      CredentialStore.save(driverEndpoint, credentials)
      println("Authentication successful!")
      return credentials
    }
  }

  private suspend fun requestDeviceCode(httpClient: HttpClient): DeviceCodeResponse {
    val response = httpClient.submitForm(
      url = "https://oauth2.googleapis.com/device/code",
      formParameters = parameters {
        append("client_id", GOOGLE_CLIENT_ID)
        append("scope", "openid email profile")
      }
    )

    val bodyText = response.bodyAsText()
    if (!response.status.isSuccess()) {
      throw RuntimeException("Device code request failed (${response.status}): $bodyText")
    }

    val body = objectMapper.readTree(bodyText)
    return DeviceCodeResponse(
      deviceCode = body["device_code"]?.asText()
        ?: throw RuntimeException("Missing device_code in response: $bodyText"),
      userCode = body["user_code"]?.asText()
        ?: throw RuntimeException("Missing user_code in response: $bodyText"),
      verificationUri = (body["verification_uri"] ?: body["verification_url"])?.asText()
        ?: throw RuntimeException("Missing verification_uri/verification_url in response: $bodyText"),
      expiresIn = body["expires_in"]?.asLong() ?: 300,
      interval = body["interval"]?.asLong() ?: 5,
    )
  }

  private suspend fun pollForTokens(
    httpClient: HttpClient,
    deviceCode: DeviceCodeResponse
  ): Credentials? {
    val expiresAt = Instant.now().plusSeconds(deviceCode.expiresIn)
    var interval = deviceCode.interval * 1000L

    print("Waiting for authentication")
    while (Instant.now().isBefore(expiresAt)) {
      delay(interval)
      print(".")
      System.out.flush()

      try {
        val response = httpClient.submitForm(
          url = "https://oauth2.googleapis.com/token",
          formParameters = parameters {
            append("client_id", GOOGLE_CLIENT_ID)
            append("client_secret", GOOGLE_CLIENT_SECRET) // It's not obligatory for limited-input-device, but Google OAuth2 requires it (buggy implementation)
            append("device_code", deviceCode.deviceCode)
            append("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
          }
        )

        val body = objectMapper.readTree(response.bodyAsText())

        if (response.status.isSuccess()) {
          println(" done!")
          val accessToken = body["access_token"]?.asText() ?: return null
          val refreshToken = body["refresh_token"]?.asText()
          val idToken = body["id_token"]?.asText()
          val expiresIn = body["expires_in"]?.asLong() ?: 3600

          return Credentials(
            accessToken = accessToken,
            refreshToken = refreshToken,
            idToken = idToken,
            expiry = Instant.now().plusSeconds(expiresIn),
          )
        }

        when (body["error"]?.asText()) {
          "authorization_pending" -> {
          }

          "slow_down" -> {
            interval += 5000
          }

          "access_denied" -> {
            println()
            println("Access denied by user")
            return null
          }

          "expired_token" -> {
            println()
            println("Device code expired. Please try again.")
            return null
          }

          else -> {
            println()
            println("Error: ${body["error"]?.asText()} - ${body["error_description"]?.asText()}")
            return null
          }
        }
      } catch (e: Exception) {
        println()
        println("Error polling for tokens: ${e.message}")
        return null
      }
    }

    println()
    println("Authentication timed out. Please try again.")
    return null
  }

  private data class DeviceCodeResponse(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val expiresIn: Long,
    val interval: Long,
  )
}
