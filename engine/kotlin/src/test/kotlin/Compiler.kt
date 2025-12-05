package org.jetbrains.ifed.engine.kotlin

import kotlinx.io.bytestring.ByteString
import java.io.File

fun compile(source: String, tempDir: File): ByteString {
  val sourceFile = tempDir.resolve("Plan-${System.nanoTime()}.kt")
  sourceFile.writeText(source)
  val outputJar = tempDir.resolve("plan-${System.nanoTime()}.jar")
  val compileProcess = ProcessBuilder(
    "kotlinc",
    sourceFile.absolutePath,
    "-d", outputJar.absolutePath,
    "-cp", System.getProperty("java.class.path")
  )
    .directory(tempDir)
    .redirectErrorStream(true)
    .start()

  val compileOutput = compileProcess.inputStream.bufferedReader().readText()
  val exitCode = compileProcess.waitFor()
  if (exitCode != 0) {
    throw IllegalStateException("Kotlin compilation failed with exit code $exitCode:\n$compileOutput")
  }

  if (!outputJar.exists()) {
    throw IllegalStateException("JAR file was not created")
  }

  return ByteString(outputJar.readBytes())
}
