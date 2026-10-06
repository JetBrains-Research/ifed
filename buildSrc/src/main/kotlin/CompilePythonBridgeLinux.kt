package buildsrc.convention

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.FileTree
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Provider
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

@CacheableTask
abstract class CompilePythonBridgeLinux : DefaultTask() {
  @get:Input abstract val platform: Property<String>
  @get:Input abstract val image: Property<String>
  @get:Input abstract val entrySource: Property<String>
  @get:InputDirectory
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val sourceDir: DirectoryProperty
  @get:Internal abstract val scriptsDir: DirectoryProperty
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  val buildScripts: Provider<FileTree>
    get() = scriptsDir.map { directory ->
      directory.asFileTree.matching { include("compile-python-bridge.sh", "build-python-bridge-linux.sh") }
    }
  @get:OutputFile abstract val outputFile: RegularFileProperty

  init {
    image.convention("ubuntu:noble")
  }

  @TaskAction
  fun compile() {
    val process = ProcessBuilder(
      "sh", scriptsDir.file("build-python-bridge-linux.sh").get().asFile.absolutePath,
      platform.get(), image.get(), sourceDir.get().asFile.absolutePath,
      outputFile.get().asFile.absolutePath, entrySource.get()
    ).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    if (process.waitFor() != 0) {
      throw GradleException("Failed to compile Python bridge for ${platform.get()}:\n$output")
    }
    logger.info(output)
  }
}
