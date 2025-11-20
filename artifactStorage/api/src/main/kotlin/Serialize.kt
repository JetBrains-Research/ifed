package org.jetbrains.ifed.artifactStorage.api

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule

fun ArtifactStorageSpec.encode(): ByteArray {
  // todo: for production it's needed to do encrypted encode/decode
  val mapper: ObjectMapper = ObjectMapper().registerKotlinModule()
  return mapper.writeValueAsBytes(this)
}

fun ArtifactStorageSpec.Companion.decode(json: ByteArray): ArtifactStorageSpec {
  val mapper: ObjectMapper = ObjectMapper().registerKotlinModule()
  return mapper.readValue(json, ArtifactStorageSpec::class.java)
}
