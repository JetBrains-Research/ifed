package org.jetbrains.ifed.tool

import kotlinx.io.bytestring.ByteString
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments
import org.jetbrains.kotlin.cli.common.messages.MessageRenderer
import org.jetbrains.kotlin.cli.common.messages.PrintingMessageCollector
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.config.Services
import java.io.File

fun compile(source: String, tempDir: File, sourceFileName: String = "Plan-${System.nanoTime()}.kt"): ByteString {
  val sourceFile = tempDir.resolve(sourceFileName)
  sourceFile.writeText(source)
  val outputJar = tempDir.resolve("${sourceFileName.removeSuffix(".kt")}-${System.nanoTime()}.jar")

  // Filter classpath to only include existing entries to avoid compiler warnings
  val filteredClasspath = System.getProperty("java.class.path")
    .split(File.pathSeparator)
    .filter { File(it).exists() }
    .joinToString(File.pathSeparator)

  val args = K2JVMCompilerArguments().apply {
    freeArgs = listOf(sourceFile.absolutePath)
    destination = outputJar.absolutePath
    classpath = filteredClasspath
    noReflect = true
    noStdlib = true  // Don't look for stdlib in kotlin-home, it's already in the classpath
  }

  val messageCollector = PrintingMessageCollector(System.err, MessageRenderer.PLAIN_FULL_PATHS, false)
  val compiler = K2JVMCompiler()
  val exitCode = compiler.exec(messageCollector, Services.EMPTY, args)
  if (exitCode != ExitCode.OK) {
    throw IllegalStateException("Kotlin compilation failed with exit code $exitCode")
  }

  if (!outputJar.exists()) {
    throw IllegalStateException("JAR file was not created")
  }

  return ByteString(outputJar.readBytes())
}
