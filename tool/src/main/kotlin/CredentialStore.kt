package org.jetbrains.ifed.tool

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.time.Instant

data class Credentials(
  @get:JsonProperty("access_token") @param:JsonProperty("access_token") val accessToken: String,
  @get:JsonProperty("refresh_token") @param:JsonProperty("refresh_token") val refreshToken: String?,
  @get:JsonProperty("id_token") @param:JsonProperty("id_token") val idToken: String?,
  @get:JsonProperty("expiry") @param:JsonProperty("expiry") val expiry: Instant
) {
  fun isExpired(): Boolean = Instant.now().isAfter(expiry)
}

object CredentialStore {
  private val credentialsDir = File(System.getProperty("user.home"), ".ifed")
  private val credentialsFile = File(credentialsDir, "credentials.json")

  private val objectMapper = ObjectMapper()
    .registerKotlinModule()
    .registerModule(JavaTimeModule())
    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    .configure(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, false)

  fun save(credentials: Credentials) {
    if (!credentialsDir.exists()) {
      credentialsDir.mkdirs()
    }
    objectMapper.writerWithDefaultPrettyPrinter().writeValue(credentialsFile, credentials)
    try {
      Files.setPosixFilePermissions(
        credentialsFile.toPath(),
        setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
      )
    } catch (_: UnsupportedOperationException) {
    }
  }

  fun load(): Credentials? {
    if (!credentialsFile.exists()) {
      return null
    }
    return try {
      objectMapper.readValue(credentialsFile, Credentials::class.java)
    } catch (_: Exception) {
      null
    }
  }

  fun clear() {
    if (credentialsFile.exists()) {
      credentialsFile.delete()
    }
  }
}
