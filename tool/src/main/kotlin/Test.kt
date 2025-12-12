package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments
import org.jetbrains.kotlin.cli.common.messages.MessageRenderer
import org.jetbrains.kotlin.cli.common.messages.PrintingMessageCollector
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.config.Services
import java.io.File
import java.net.URLClassLoader

@OptIn(ExperimentalCli::class)
class Test : Subcommand("test", "Compile and run test() function from Kotlin files in directory") {
  private val taskDir by argument(
    ArgType.String,
    fullName = "task-dir",
    description = "Directory containing Kotlin files"
  )

  override fun execute() {
    val dir = File(taskDir)

    if (!dir.exists() || !dir.isDirectory) {
      error("Directory '$taskDir' does not exist or is not a directory")
    }

    val ktFiles = dir.listFiles { file -> file.extension == "kt" }
      ?: error("Cannot read directory '$taskDir'")

    if (ktFiles.isEmpty()) {
      error("No .kt files found in directory '$taskDir'")
    }

    val sourceCode = ktFiles.joinToString("\n\n") { file ->
      file.readText()
    }

    val tempDir = File.createTempFile("ifed-test-", "").apply {
      delete()
      mkdirs()
    }

    try {
      val sourceFile = tempDir.resolve("Task.kt")
      sourceFile.writeText(sourceCode)

      val outputJar = tempDir.resolve("task.jar")
      val args = K2JVMCompilerArguments().apply {
        freeArgs = listOf(sourceFile.absolutePath)
        destination = outputJar.absolutePath
        classpath = System.getProperty("java.class.path")
        noReflect = true
        noStdlib = true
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

      // Load the JAR and execute test() function
      val classLoader = URLClassLoader(arrayOf(outputJar.toURI().toURL()), this::class.java.classLoader)
      val taskKt = classLoader.loadClass("TaskKt")
      val testMethod = taskKt.getDeclaredMethod("test")
      testMethod.invoke(null)

    } catch (e: Exception) {
      System.err.println("Error during compilation or execution:")
      e.printStackTrace()
      throw e
    } finally {
      // Clean up temporary directory
      tempDir.deleteRecursively()
    }
  }
}
