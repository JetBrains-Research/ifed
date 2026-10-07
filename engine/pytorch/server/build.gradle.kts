import buildsrc.convention.CompilePythonBridgeLinux
import org.gradle.internal.os.OperatingSystem

plugins {
  id("buildsrc.convention.kotlin-jvm")
}

val cppSrc = layout.projectDirectory.dir("src/main/cpp")
val nativeOutDir = layout.buildDirectory.dir("generated-resources")

// --- Server-side native build (Python embed, no libtorch) ---

@CacheableTask
abstract class CompileServerBridgeMacOS : DefaultTask() {
  @get:InputDirectory
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val sourceDir: DirectoryProperty

  @get:OutputFile
  abstract val outputFile: RegularFileProperty

  @TaskAction
  fun compile() {
    val library = outputFile.get().asFile
    library.parentFile.mkdirs()
    val pythonConfig = ProcessBuilder("python3-config", "--includes")
      .redirectErrorStream(true).start()
    val pythonIncludes = pythonConfig.inputStream.bufferedReader().readText().trim()
    if (pythonConfig.waitFor() != 0) {
      throw GradleException("python3-config not found. Install Python 3.11+ dev headers.")
    }
    val javaHome = System.getProperty("java.home")
    val process = ProcessBuilder(
      "sh", "-c",
      "c++ -O2 -shared -fPIC -std=c++17 " +
        "-I$javaHome/include -I$javaHome/include/darwin " +
        "$pythonIncludes " +
        "-o ${library.absolutePath} " +
        "${sourceDir.get().asFile.absolutePath}/jni_bridge.cpp " +
        "${sourceDir.get().asFile.absolutePath}/python_embed.cpp " +
        "-undefined dynamic_lookup"
    ).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    val exitCode = process.waitFor()
    if (exitCode != 0) {
      throw GradleException("Failed to compile server bridge for osx-aarch64:\n$output")
    }
  }
}

val compileMacOS = tasks.register<CompileServerBridgeMacOS>("compileServerBridge_osx_aarch64") {
  sourceDir = cppSrc
  outputFile = nativeOutDir.map { it.file("libpytorch_bridge-osx-aarch64.dylib") }
}

val compileLinuxX86 = tasks.register<CompilePythonBridgeLinux>("compileServerBridge_linux_x86_64") {
  platform = "linux/amd64"
  entrySource = "jni_bridge.cpp"
  sourceDir = cppSrc
  scriptsDir = rootProject.layout.projectDirectory.dir("script/native")
  outputFile = nativeOutDir.map { it.file("libpytorch_bridge-linux-x86_64.so") }
}

val compileLinuxArm = tasks.register<CompilePythonBridgeLinux>("compileServerBridge_linux_aarch64") {
  platform = "linux/arm64"
  entrySource = "jni_bridge.cpp"
  sourceDir = cppSrc
  scriptsDir = rootProject.layout.projectDirectory.dir("script/native")
  outputFile = nativeOutDir.map { it.file("libpytorch_bridge-linux-aarch64.so") }
}

sourceSets.main { resources.srcDir(nativeOutDir) }

val os: OperatingSystem = OperatingSystem.current()
val arch: String = System.getProperty("os.arch")
val nativeCompileTasks = mutableListOf<TaskProvider<*>>()
if (os.isMacOsX && arch == "aarch64") {
  nativeCompileTasks.add(compileMacOS)
} else if (os.isLinux) {
  if (arch == "amd64" || arch == "x86_64") nativeCompileTasks.add(compileLinuxX86)
  if (arch == "aarch64") nativeCompileTasks.add(compileLinuxArm)
}

tasks.processResources {
  dependsOn(nativeCompileTasks)
}

// --- Kotlin dependencies ---

dependencies {
  implementation(project(":engine:api:server"))
  implementation(project(":engine:sandbox:api"))
  implementation(project(":engine:sandbox:pool"))
  implementation(project(":common:std"))
  implementation(project(":common:pyruntime"))
  implementation(project(":engine:pytorch:common"))
  implementation(libs.kotlinxCoroutines)
  implementation(libs.bundles.logging)
  implementation(libs.jacksonModule)

  testImplementation(kotlin("test"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(project(":common:safetensors"))
}

val tierNeedsVenv = extra["ifedTierNeedsVenv"] as Boolean
tasks.test {
  val testVenvDir = rootProject.layout.buildDirectory.dir("pytorch-test-venv").get().asFile
  systemProperty("pytorch.test.venv", testVenvDir.absolutePath)
  // Tiers that skip the venv must not track it either, or Gradle sees an input with no producer.
  if (tierNeedsVenv) {
    dependsOn(rootProject.tasks.named("setupPytorchVenv"))
    // Track the venv (python version, wheel-vs-editable installs) so a rebuilt env re-runs tests instead of coasting up-to-date.
    inputs.files(rootProject.fileTree(testVenvDir) { exclude("**/__pycache__/**", "**/*.pyc") })
      .withPropertyName("pytorchTestVenv")
      .withPathSensitivity(PathSensitivity.RELATIVE)
  }
}
