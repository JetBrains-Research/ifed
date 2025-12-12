package org.jetbrains.ifed.tool

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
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

    val ktFiles = dir.listFiles { file -> file.extension == "kt" } ?: error("Cannot read directory '$taskDir'")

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
      val jarBytes = compile(sourceCode, tempDir, "Task.kt")
      val jarFile = tempDir.resolve("task.jar")
      jarFile.writeBytes(jarBytes.toByteArray())
      val classLoader = URLClassLoader(arrayOf(jarFile.toURI().toURL()), this::class.java.classLoader)
      val taskKt = classLoader.loadClass("TaskKt")
      val testMethod = taskKt.getDeclaredMethod("test")
      testMethod.invoke(null)

    } catch (e: Exception) {
      System.err.println("Error during compilation or execution:")
      e.printStackTrace()
      throw e
    } finally {
      tempDir.deleteRecursively()
    }
  }
}
