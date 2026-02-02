package org.jetbrains.ifed.tool

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.core.type.TypeReference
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

  private val mapType = object : TypeReference<MutableMap<String, Credentials>>() {}

  fun save(endpoint: String, creds: Credentials) {
    val allCreds = loadAll().toMutableMap()
    allCreds[normalizeEndpoint(endpoint)] = creds
    saveAll(allCreds)
  }

  fun find(endpoint: String): Credentials? {
    return loadAll()[normalizeEndpoint(endpoint)]
  }

  private fun loadAll(): Map<String, Credentials> {
    if (!credentialsFile.exists()) {
      return emptyMap()
    }
    return try {
      objectMapper.readValue(credentialsFile, mapType)
    } catch (_: Exception) {
      emptyMap()
    }
  }

  private fun saveAll(creds: Map<String, Credentials>) {
    if (!credentialsDir.exists()) {
      credentialsDir.mkdirs()
    }
    objectMapper.writerWithDefaultPrettyPrinter().writeValue(credentialsFile, creds)
    try {
      Files.setPosixFilePermissions(
        credentialsFile.toPath(),
        setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
      )
    } catch (_: UnsupportedOperationException) {
    }
  }

  private fun normalizeEndpoint(endpoint: String): String {
    return endpoint.trimEnd('/')
  }
}
