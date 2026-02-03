package org.jetbrains.ifed.tool

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.module.kotlin.readValue
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.delay
import java.io.Closeable
import java.time.Instant

data class DeviceCodeResponse(
  val deviceCode: String,
  val userCode: String,
  val verificationUri: String,
  val expiresIn: Long,
  val interval: Long,
)

sealed class TokenResult {
  data class Success(val credentials: Credentials) : TokenResult()
  data object Pending : TokenResult()
  data class SlowDown(val newInterval: Long) : TokenResult()
  data class Error(val error: String, val description: String?) : TokenResult()
}

class AuthClient(
  private val clientId: String,
  private val clientSecret: String,
  private val scopes: String = "openid email profile",
) : Closeable {
  private val client = HttpClient(CIO) { engine { requestTimeout = 30000 } }
  private val mapper = ObjectMapper()
    .registerKotlinModule()
    .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)


  suspend fun getDeviceCode(): DeviceCodeResponse {
    val response = client.submitForm(
      url = "https://oauth2.googleapis.com/device/code",
      formParameters = parameters {
        append("client_id", clientId)
        append("scope", scopes)
      }
    )

    val bodyText = response.bodyAsText()
    if (!response.status.isSuccess()) {
      throw RuntimeException("Device code request failed (${response.status}): $bodyText")
    }

    return mapper.readValue<DeviceCodeResponse>(bodyText)
  }

  suspend fun exchangeDeviceCode(deviceCode: String): TokenResult {
    val response = client.submitForm(
      url = "https://oauth2.googleapis.com/token",
      formParameters = parameters {
        append("client_id", clientId)
        append("client_secret", clientSecret)
        append("device_code", deviceCode)
        append("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
      }
    )

    val body = mapper.readTree(response.bodyAsText())

    if (response.status.isSuccess()) {
      val accessToken = body["access_token"]?.asText()
        ?: return TokenResult.Error("missing_token", "No access_token in response")
      val refreshToken = body["refresh_token"]?.asText()
      val idToken = body["id_token"]?.asText()
      val expiresIn = body["expires_in"]?.asLong() ?: 3600

      return TokenResult.Success(
        Credentials(
          accessToken = accessToken,
          refreshToken = refreshToken,
          idToken = idToken,
          expiry = Instant.now().plusSeconds(expiresIn),
        )
      )
    }

    return when (val error = body["error"]?.asText()) {
      "authorization_pending" -> TokenResult.Pending
      "slow_down" -> TokenResult.SlowDown(5000)
      else -> TokenResult.Error(error ?: "unknown", body["error_description"]?.asText())
    }
  }

  suspend fun refreshToken(refreshToken: String): Credentials? {
    val response = client.submitForm(
      url = "https://oauth2.googleapis.com/token",
      formParameters = parameters {
        append("client_id", clientId)
        append("client_secret", clientSecret)
        append("refresh_token", refreshToken)
        append("grant_type", "refresh_token")
      }
    )

    val bodyText = response.bodyAsText()
    if (!response.status.isSuccess()) {
      return null
    }

    val body = mapper.readTree(bodyText)
    val accessToken = body["access_token"]?.asText() ?: return null
    val newRefreshToken = body["refresh_token"]?.asText() ?: refreshToken
    val idToken = body["id_token"]?.asText()
    val expiresIn = body["expires_in"]?.asLong() ?: 3600

    return Credentials(
      accessToken = accessToken,
      refreshToken = newRefreshToken,
      idToken = idToken,
      expiry = Instant.now().plusSeconds(expiresIn),
    )
  }

  suspend fun pollForTokens(deviceCodeResponse: DeviceCodeResponse): Credentials? {
    val expiresAt = Instant.now().plusSeconds(deviceCodeResponse.expiresIn)
    var interval = deviceCodeResponse.interval * 1000L

    print("Waiting for authentication")
    while (Instant.now().isBefore(expiresAt)) {
      delay(interval)
      print(".")
      System.out.flush()

      when (val result = exchangeDeviceCode(deviceCodeResponse.deviceCode)) {
        is TokenResult.Success -> {
          println(" done!")
          return result.credentials
        }

        is TokenResult.Pending -> {}
        is TokenResult.SlowDown -> {
          interval += result.newInterval
        }

        is TokenResult.Error -> {
          println()
          println("Error: ${result.error} - ${result.description ?: "No details"}")
          return null
        }
      }
    }

    println()
    println("Authentication timed out. Please try again.")
    return null
  }

  override fun close() {
    client.close()
  }
}
