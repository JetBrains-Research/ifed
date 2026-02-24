package org.jetbrains.ifed.engine.sandbox.common

fun extractErrorMessage(e: Exception): String {
  val root = generateSequence<Throwable>(e) { it.cause }.last()
  val userFrame = root.stackTrace.firstOrNull { frame ->
    val cls = frame.className
    !cls.startsWith("java.") &&
      !cls.startsWith("javax.") &&
      !cls.startsWith("sun.") &&
      !cls.startsWith("jdk.") &&
      !cls.startsWith("kotlin.") &&
      !cls.startsWith("org.jetbrains.ifed.")
  }
  val location = userFrame?.let { " at ${it.fileName}:${it.lineNumber}" } ?: ""
  return "${root::class.simpleName}: ${root.message}$location"
}
