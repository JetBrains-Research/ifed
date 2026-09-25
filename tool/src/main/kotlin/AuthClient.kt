package org.jetbrains.ifed.tool

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.module.kotlin.readValue
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import java.io.Closeable
import java.time.Instant

data class DeviceCodeRequest(
  val clientId: String,
  val scope: String,
)

data class DeviceCodeResponse(
  val deviceCode: String,
  val userCode: String,
  val verificationUrl: String,
  val expiresIn: Long,
  val interval: Long,
)

data class DeviceTokenRequest(
  val clientId: String,
  val clientSecret: String,
  val deviceCode: String,
  val grantType: String = "urn:ietf:params:oauth:grant-type:device_code",
)

data class RefreshTokenRequest(
  val clientId: String,
  val clientSecret: String,
  val refreshToken: String,
  val grantType: String = "refresh_token",
)

data class TokenResponse(
  val accessToken: String,
  val refreshToken: String?,
  val idToken: String?,
  val expiresIn: Long,
)

data class ErrorResponse(
  val error: String,
  val errorDescription: String?,
)

sealed class TokenResult {
  data class Success(val credentials: Credentials) : TokenResult()
  data object Pending : TokenResult()
  data class SlowDown(val newInterval: Long) : TokenResult()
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
    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

  @Suppress("UNCHECKED_CAST")
  private fun <T> T.build(): Parameters {
    val map = mapper.convertValue(this, Map::class.java) as Map<String, Any>
    return parameters {
      map.forEach { (key, value) -> append(key, value.toString()) }
    }
  }

  suspend fun getDeviceCode(): DeviceCodeResponse {
    val response = client.submitForm(
      url = "https://oauth2.googleapis.com/device/code",
      formParameters = DeviceCodeRequest(
        clientId = clientId,
        scope = scopes
      ).build()
    )

    val body = response.bodyAsText()
    if (!response.status.isSuccess()) {
      throw RuntimeException("Device code request failed (${response.status}): $body")
    }

    return mapper.readValue<DeviceCodeResponse>(body)
  }

  suspend fun getToken(deviceCode: String): TokenResult {
    val response = client.submitForm(
      url = "https://oauth2.googleapis.com/token",
      formParameters = DeviceTokenRequest(
        clientId = clientId,
        clientSecret = clientSecret,
        deviceCode = deviceCode
      ).build()
    )

    val body = response.bodyAsText()
    if (response.status.isSuccess()) {
      return TokenResult.Success(parseCredentials(body))
    }

    val errorResponse = mapper.readValue<ErrorResponse>(body)
    return when (errorResponse.error) {
      "authorization_pending" -> TokenResult.Pending
      "slow_down" -> TokenResult.SlowDown(5000)
      else -> throw RuntimeException("Token request failed: ${errorResponse.toMessage()}")
    }
  }

  suspend fun refresh(refreshToken: String, fallbackIdToken: String? = null): Credentials {
    val response = client.submitForm(
      url = "https://oauth2.googleapis.com/token",
      formParameters = RefreshTokenRequest(
        clientId = clientId,
        clientSecret = clientSecret,
        refreshToken = refreshToken
      ).build()
    )

    val body = response.bodyAsText()
    if (!response.status.isSuccess()) {
      val error = mapper.readValue<ErrorResponse>(body)
      throw RuntimeException("Token refresh failed: ${error.toMessage()}")
    }

    return parseCredentials(body, refreshToken, fallbackIdToken)
  }

  private fun parseCredentials(
    body: String,
    fallbackRefreshToken: String? = null,
    fallbackIdToken: String? = null
  ): Credentials {
    val token = mapper.readValue<TokenResponse>(body)
    return Credentials(
      clientId = clientId,
      clientSecret = clientSecret,
      accessToken = token.accessToken,
      refreshToken = token.refreshToken ?: fallbackRefreshToken,
      idToken = token.idToken ?: fallbackIdToken,
      expiry = Instant.now().plusSeconds(token.expiresIn),
    )
  }

  private fun ErrorResponse.toMessage(): String {
    val description = errorDescription ?: "No details"
    return "$error - $description"
  }

  override fun close() {
    client.close()
  }
}
