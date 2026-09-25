package org.jetbrains.ifed.tool

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.time.Instant

data class Credentials(
  val clientId: String,
  val clientSecret: String,
  val accessToken: String,
  val refreshToken: String?,
  val idToken: String?,
  val expiry: Instant
) {
  companion object {
    private val mapper = ObjectMapper()
      .registerKotlinModule()
      .registerModule(JavaTimeModule())
      .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
      .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
      .configure(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, false)

    fun load(file: File): Credentials? {
      if (!file.exists()) {
        return null
      }
      return try {
        mapper.readValue(file, Credentials::class.java).takeIf {
          it.clientId.isNotBlank() && it.clientSecret.isNotBlank()
        }
      } catch (_: Exception) {
        null
      }
    }
  }

  fun save(file: File) {
    file.parentFile?.mkdirs()
    mapper.writerWithDefaultPrettyPrinter().writeValue(file, this)
    try {
      Files.setPosixFilePermissions(
        file.toPath(),
        setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
      )
    } catch (_: UnsupportedOperationException) {
      // POSIX permissions not supported on Windows
    }
  }

  @JsonIgnore
  fun isExpired(): Boolean = Instant.now().isAfter(expiry)
}
