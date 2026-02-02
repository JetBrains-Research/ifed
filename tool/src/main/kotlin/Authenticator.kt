package org.jetbrains.ifed.tool

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.delay
import org.jetbrains.ifed.driver.client.DriverClient
import java.time.Instant

object Authenticator {
  private const val NO_AUTH_CLIENT_ID = "noauth"
  private val objectMapper = ObjectMapper().registerKotlinModule()

  suspend fun ensureAuthenticated(driverEndpoint: String): Credentials? {
    val driverClient = DriverClient(driverEndpoint)
    val clientId = try {
      driverClient.getOAuthConfig().clientId
    } catch (e: Exception) {
      throw RuntimeException("Failed to fetch OAuth config from driver: ${e.message}", e)
    }

    if (clientId == NO_AUTH_CLIENT_ID) {
      return null
    }

    val existing = CredentialStore.find(driverEndpoint)
    if (existing != null && !existing.isExpired()) {
      return existing
    }

    if (existing?.isExpired() == true) {
      println("Credentials expired. Please re-authenticate.")
    } else {
      println("Authentication required.")
    }

    return authenticate(driverEndpoint, clientId)
  }

  private suspend fun authenticate(driverEndpoint: String, clientId: String): Credentials {
    val httpClient = HttpClient(CIO) {
      engine {
        requestTimeout = 30000
      }
    }

    httpClient.use { httpClient ->
      val deviceCodeResponse = requestDeviceCode(httpClient, clientId)
        ?: throw RuntimeException("Failed to request device code")

      println()
      println("To authenticate, visit: ${deviceCodeResponse.verificationUri}")
      println("And enter code: ${deviceCodeResponse.userCode}")
      println()

      val credentials = pollForTokens(httpClient, clientId, deviceCodeResponse)
        ?: throw RuntimeException("Authentication failed or timed out")

      CredentialStore.save(driverEndpoint, credentials)
      println("Authentication successful!")
      return credentials
    }
  }

  private suspend fun requestDeviceCode(httpClient: HttpClient, clientId: String): DeviceCodeResponse? {
    return try {
      val response = httpClient.submitForm(
        url = "https://oauth2.googleapis.com/device/code",
        formParameters = parameters {
          append("client_id", clientId)
          append("scope", "openid email profile")
        }
      )

      if (!response.status.isSuccess()) {
        println("Device code request failed: ${response.status}")
        println(response.bodyAsText())
        return null
      }

      val body = objectMapper.readTree(response.bodyAsText())
      DeviceCodeResponse(
        deviceCode = body["device_code"]?.asText() ?: return null,
        userCode = body["user_code"]?.asText() ?: return null,
        verificationUri = body["verification_uri"]?.asText() ?: return null,
        expiresIn = body["expires_in"]?.asLong() ?: 300,
        interval = body["interval"]?.asLong() ?: 5,
      )
    } catch (e: Exception) {
      println("Error requesting device code: ${e.message}")
      null
    }
  }

  private suspend fun pollForTokens(
    httpClient: HttpClient,
    clientId: String,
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
            append("client_id", clientId)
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
