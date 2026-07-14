import org.gradle.internal.os.OperatingSystem

plugins {
  id("buildsrc.convention.kotlin-jvm")
}

val cppSrc = layout.projectDirectory.dir("src/main/cpp")
val nativeOutDir = layout.buildDirectory.dir("generated-resources")

// --- Server-side native build (Python embed, no libtorch) ---

@CacheableTask
abstract class CompileServerBridgeLinux : DefaultTask() {
  @get:Input
  abstract val arch: Property<String>

  @get:Input
  abstract val platform: Property<String>

  @get:InputDirectory
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val sourceDir: DirectoryProperty

  @get:OutputDirectory
  abstract val outputDir: DirectoryProperty

  @TaskAction
  fun compile() {
    val outDir = outputDir.get().asFile
    outDir.mkdirs()
    val archSuffix = arch.get()
    val process = ProcessBuilder(
      "docker", "run", "--rm", "--platform", platform.get(),
      "-v", "${sourceDir.get().asFile.absolutePath}:/src:ro",
      "-v", "${outDir.absolutePath}:/out",
      "python:3.11-slim",
      "sh", "-c",
      "apt-get update -qq && apt-get install -y -qq g++ python3-dev openjdk-17-jdk-headless > /dev/null 2>&1 && " +
        "g++ -O2 -shared -fPIC -std=c++17 " +
        "-I/usr/lib/jvm/java-17-openjdk-*/include " +
        "-I/usr/lib/jvm/java-17-openjdk-*/include/linux " +
        "$(python3-config --includes) " +
        "-o /out/libpytorch_bridge-linux-$archSuffix.so " +
        "/src/jni_bridge.cpp /src/python_embed.cpp " +
        "-Wl,--unresolved-symbols=ignore-in-shared-libs"
    ).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    val exitCode = process.waitFor()
    if (exitCode != 0) {
      throw GradleException("Failed to compile server bridge for linux-$archSuffix:\n$output")
    }
  }
}

@CacheableTask
abstract class CompileServerBridgeMacOS : DefaultTask() {
  @get:InputDirectory
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val sourceDir: DirectoryProperty

  @get:OutputDirectory
  abstract val outputDir: DirectoryProperty

  @TaskAction
  fun compile() {
    val outDir = outputDir.get().asFile
    outDir.mkdirs()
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
        "-o ${outDir.absolutePath}/libpytorch_bridge-osx-aarch64.dylib " +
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
  outputDir = nativeOutDir
}

val compileLinuxX86 = tasks.register<CompileServerBridgeLinux>("compileServerBridge_linux_x86_64") {
  arch = "x86_64"
  platform = "linux/amd64"
  sourceDir = cppSrc
  outputDir = nativeOutDir
}

val compileLinuxArm = tasks.register<CompileServerBridgeLinux>("compileServerBridge_linux_aarch64") {
  arch = "aarch64"
  platform = "linux/arm64"
  sourceDir = cppSrc
  outputDir = nativeOutDir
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

// single source of truth: torch generated into the catalog from engine/pytorch/contract/versions.json, resolved at config time so it's a config-cache input
val versionsJson = rootProject.layout.projectDirectory.file("engine/pytorch/contract/versions.json")
val torchVersion: String = providers.fileContents(versionsJson).asText.map {
  (groovy.json.JsonSlurper().parseText(it) as? Map<*, *>)?.get("torch") as? String
    ?: error("torch missing in engine/pytorch/contract/versions.json")
}.get()

tasks.processResources {
  dependsOn(nativeCompileTasks)
  inputs.file(versionsJson)
  val torch = torchVersion // local capture: the filter action must not reference the script object (config cache)
  filesMatching("pyproject.toml") {
    filter<org.apache.tools.ant.filters.ReplaceTokens>("tokens" to mapOf("torch" to torch))
  }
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
  if (tierNeedsVenv) dependsOn(rootProject.tasks.named("setupPytorchVenv"))
  val testVenvDir = rootProject.layout.buildDirectory.dir("pytorch-test-venv").get().asFile
  systemProperty("pytorch.test.venv", testVenvDir.absolutePath)
  // Track the venv (python version, wheel-vs-editable installs) so a rebuilt env re-runs tests instead of coasting up-to-date.
  inputs.files(rootProject.fileTree(testVenvDir) { exclude("**/__pycache__/**", "**/*.pyc") })
    .withPropertyName("pytorchTestVenv")
    .withPathSensitivity(PathSensitivity.RELATIVE)
}
