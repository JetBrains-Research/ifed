package org.jetbrains.ifed.tool

import org.jetbrains.ifed.common.std.resource
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.slf4j.LoggerFactory
import java.io.File

private val log = LoggerFactory.getLogger("org.jetbrains.ifed.tool.TaskNewCmd")

private object ResourceAnchor

private val SAFE_NAME_PATTERN = Regex("[a-zA-Z0-9._-]+")

fun scaffoldTask(taskName: String, taskType: ExecutionEngineType) {
  val taskDir = File(taskName)
  val projectName = taskDir.name
  require(SAFE_NAME_PATTERN.matches(projectName) && projectName != "." && projectName != "..") {
    "Task name '${projectName}' contains invalid characters. Use only letters, digits, dots, hyphens, and underscores."
  }
  if (taskDir.exists()) error("Directory '$taskName' already exists")
  taskDir.mkdirs()
  val createdFiles = mutableListOf<Pair<String, String>>()
  val engineDir = taskType.name.lowercase()
  for (filename in listOf("task.yaml", "simulation.yaml")) {
    val file = File(taskDir, filename)
    // Use engine-specific template if available, fall back to default
    val template = try {
      resource(ResourceAnchor, "templates/$engineDir/$filename")
    } catch (_: Exception) {
      resource(ResourceAnchor, "templates/$filename")
    }
    file.writeText(template)
    val description = when (filename) {
      "task.yaml" -> "Task configuration (population, iterations, policies...)"
      "simulation.yaml" -> "Simulation agents configuration"
      else -> ""
    }
    createdFiles.add(file.name to description)
  }

  val taskPlan = TaskPlan.create(taskDir.toPath(), taskType, taskDir.toPath())
  taskPlan.template()
  when (taskType) {
    ExecutionEngineType.KOTLIN -> {
      // Write Gradle build files
      val buildGradle = resource(ResourceAnchor, "templates/kotlin/build.gradle.kts")
      File(taskDir, "build.gradle.kts").writeText(buildGradle)
      val settingsGradle = resource(ResourceAnchor, "templates/kotlin/settings.gradle.kts")
        .replace("{{taskName}}", projectName)
      File(taskDir, "settings.gradle.kts").writeText(settingsGradle)
      val readme = resource(ResourceAnchor, "templates/kotlin/README.md")
      File(taskDir, "README.md").writeText(readme)
      createdFiles.add("src/main/kotlin/Plan.kt" to "Kotlin DSL plan (server & agent engines)")
      createdFiles.add("build.gradle.kts" to "Gradle build with ifed task shortcuts")
      createdFiles.add("settings.gradle.kts" to "Gradle project settings")
      createdFiles.add("README.md" to "Documentation")
    }
    ExecutionEngineType.PYTORCH -> {
      val makefile = resource(ResourceAnchor, "templates/pytorch/Makefile")
      File(taskDir, "Makefile").writeText(makefile)
      createdFiles.add("plan.py" to "Federated computation plan (model + server callbacks)")
      createdFiles.add("pyproject.toml" to "Python dependencies (for IDE support)")
      createdFiles.add("Makefile" to "Run shortcuts: make test | simulate | stgn | prod")
      createdFiles.add("README.md" to "Documentation")
    }

    else -> {}
  }

  // Pytorch tasks: set up the global venv + symlink + native libs eagerly so
  // the freshly-scaffolded project is immediately usable.
  if (taskType == ExecutionEngineType.PYTORCH) {
    try {
      PytorchVenvSetup.init(taskDir.toPath(), global = true)
      createdFiles.add(".venv -> ~/.ifed/pytorch/venv" to "Python environment (auto-detected by IDEs)")
    } catch (e: Exception) {
      log.warn("Failed to set up pytorch venv during scaffold: {}", e.message)
      println("Warning: could not initialize Python environment automatically.")
      println("  Run `ifed task init $taskName --global` manually to set it up.")
    }
    try {
      (taskPlan as? PytorchTaskPlan)?.ensureNativeLibs()
    } catch (e: Exception) {
      log.debug("Native libs not pre-downloaded during scaffold: {}", e.message)
    }
  }

  val typeFile = File(taskDir, "type")
  typeFile.writeText(taskType.name)
  println("Task successfully created!")
  println("$taskName/")
  val targetColumn = "   ifed task run $taskName               ".length
  createdFiles.forEachIndexed { index, (fileName, description) ->
    val isLast = index == createdFiles.size - 1
    val prefix = if (isLast) "└── " else "├── "
    val currentLength = prefix.length + fileName.length
    val padding = " ".repeat(maxOf(1, targetColumn - currentLength))
    println("$prefix$fileName$padding# $description")
  }

  // IDE detection and open command
  val ideCommands = detectIdeCommands(taskType, taskName)
  if (ideCommands.isNotEmpty()) {
    println("\nOpen in IDE:")
    for (command in ideCommands) {
      println("   $command")
    }
  }

  val planFile = when (taskType) {
    ExecutionEngineType.PYTORCH -> "plan.py"
    ExecutionEngineType.KOTLIN -> "Plan.kt"
    else -> error("Unsupported task type: $taskType")
  }

  val steps = mutableListOf(
    "ifed task test $taskName" to "Run test() function from $planFile",
    "ifed task run $taskName" to "Run task in simulated environment",
    "ifed task run $taskName --server URL" to "Run task in remote environment",
    "ifed task view $taskName PATH" to "View task result",
  )
  if (taskType == ExecutionEngineType.PYTORCH) {
    steps.add("" to "")
    steps.add("make test" to "Run test() function from plan.py")
    steps.add("make simulate" to "Run task in simulated environment")
    steps.add("make stgn" to "Run task against staging server")
    steps.add("make prod" to "Run task against production server")
  }
  val padTo = steps.maxOf { it.first.length } + 2
  println("\nNext steps:")
  for ((cmd, desc) in steps) {
    if (cmd.isEmpty()) { println(); continue }
    val padding = " ".repeat(padTo - cmd.length)
    println("   $cmd$padding# $desc")
  }

  println("\nDocumentation:")
  println("   https://github.com/JetBrains-Research/ifed/blob/main/README.md#using-the-ifed-tool")
}

private fun detectIdeCommands(taskType: ExecutionEngineType, taskName: String): List<String> {
  val commands = mutableListOf<String>()
  val isMacOs = System.getProperty("os.name").lowercase().contains("mac")

  when (taskType) {
    ExecutionEngineType.PYTORCH -> {
      detectPyCharm(isMacOs, taskName)?.let { commands.add(it) }
      detectCursor(isMacOs, taskName)?.let { commands.add(it) }
      detectVsCode(taskName)?.let { commands.add(it) }
    }

    ExecutionEngineType.KOTLIN -> {
      detectIntelliJ(isMacOs, taskName)?.let { commands.add(it) }
      detectCursor(isMacOs, taskName)?.let { commands.add(it) }
      detectVsCode(taskName)?.let { commands.add(it) }
    }

    else -> {}
  }
  return commands
}

private fun detectPyCharm(isMacOs: Boolean, taskName: String): String? {
  if (isMacOs) {
    val apps = findMacApps("PyCharm")
    if (apps.isNotEmpty()) return "pycharm $taskName"
  }
  if (isInPath("pycharm")) return "pycharm $taskName"
  return null
}

private fun detectIntelliJ(isMacOs: Boolean, taskName: String): String? {
  if (isMacOs) {
    val apps = findMacApps("IntelliJ IDEA")
    if (apps.isNotEmpty()) return "idea $taskName"
  }
  if (isInPath("idea")) return "idea $taskName"
  return null
}

private fun detectCursor(isMacOs: Boolean, taskName: String): String? {
  if (isMacOs && File("/Applications/Cursor.app").exists()) return "cursor $taskName"
  if (isInPath("cursor")) return "cursor $taskName"
  return null
}

private fun detectVsCode(taskName: String): String? {
  if (isInPath("code")) return "code $taskName"
  return null
}

private fun findMacApps(prefix: String): List<File> {
  val dirs = listOf(File("/Applications"), File(System.getProperty("user.home"), "Applications"))
  return dirs.flatMap { dir ->
    dir.listFiles { f -> f.name.startsWith(prefix) && f.name.endsWith(".app") }?.toList() ?: emptyList()
  }
}

private fun isInPath(command: String): Boolean {
  return try {
    val process = ProcessBuilder("which", command)
      .redirectErrorStream(true)
      .start()
    process.inputStream.bufferedReader().readText()
    process.waitFor() == 0
  } catch (_: Exception) {
    false
  }
}
