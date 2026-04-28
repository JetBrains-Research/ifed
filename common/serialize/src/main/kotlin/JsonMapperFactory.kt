package org.jetbrains.ifed.common.serialize

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.registerKotlinModule

/**
 * Centralised Jackson configuration so a new optional field on a `@NoArg` data class
 * doesn't immediately break older deployed binaries the moment a YAML/JSON document
 * uses it. Default behaviour:
 *   - `FAIL_ON_UNKNOWN_PROPERTIES = false` — old code silently ignores fields it
 *     doesn't know about (forward-compatible reads).
 *   - Kotlin module registered for default-arg & null-safety support.
 */
fun jsonMapper(): ObjectMapper = ObjectMapper()
  .registerKotlinModule()
  .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

fun yamlMapper(): ObjectMapper = ObjectMapper(YAMLFactory())
  .registerKotlinModule()
  .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
