package org.jetbrains.ifed.common.std

import java.nio.file.Path

fun requireEnv(name: String): String = requireNotNull(System.getenv(name)) { "$name is required" }

fun readEnvFile(envFilePath: Path): Map<String, String> = envFilePath.toFile()
    .readLines()
    .filter { it.isNotBlank() && !it.trim().startsWith("#") }
    .mapNotNull { line ->
        val parts = line.split("=", limit = 2)
        if (parts.size == 2) {
            parts[0].trim() to parts[1].trim()
        } else null
    }
    .toMap()