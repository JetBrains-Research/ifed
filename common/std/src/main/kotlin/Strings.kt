package org.jetbrains.ifed.common.std

// Parse a comma-separated list, trimming and dropping empties; null when nothing remains.
fun String.csvOrNull(): List<String>? =
  split(",").map { it.trim() }.filter { it.isNotEmpty() }.takeIf { it.isNotEmpty() }
