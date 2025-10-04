package org.jetbrains.ifed.common

fun requireEnv(name: String): String = requireNotNull(System.getenv(name)) { "$name is required" }