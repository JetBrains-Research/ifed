package org.jetbrains.ifed.tool

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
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
    val target = file.toPath().toAbsolutePath()
    Files.createDirectories(target.parent)
    val posix = Files.getFileAttributeView(target.parent, PosixFileAttributeView::class.java) != null
    val temporary = if (posix) {
      Files.createTempFile(target.parent, ".credentials-", ".tmp",
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
    } else {
      Files.createTempFile(target.parent, ".credentials-", ".tmp")
    }
    try {
      if (!posix) {
        val acl = Files.getFileAttributeView(temporary, AclFileAttributeView::class.java)
          ?: throw IOException("Cannot restrict credential file permissions")
        acl.acl = listOf(AclEntry.newBuilder()
          .setType(AclEntryType.ALLOW)
          .setPrincipal(acl.owner)
          .setPermissions(*AclEntryPermission.entries.toTypedArray())
          .build())
      }
      mapper.writerWithDefaultPrettyPrinter().writeValue(temporary.toFile(), this)
      Files.move(temporary, target, ATOMIC_MOVE, REPLACE_EXISTING)
    } finally {
      Files.deleteIfExists(temporary)
    }
  }

  @JsonIgnore
  fun isExpired(): Boolean = Instant.now().isAfter(expiry)
}
