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
        "$(python3-config --ldflags --embed) -lpython3.11"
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
    val pythonLdFlags = ProcessBuilder("python3-config", "--ldflags", "--embed")
      .redirectErrorStream(true).start().let {
        val out = it.inputStream.bufferedReader().readText().trim()
        if (it.waitFor() != 0) throw GradleException("python3-config --ldflags failed")
        out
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
        pythonLdFlags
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

tasks.processResources {
  dependsOn(nativeCompileTasks)
}

// --- Kotlin dependencies ---

dependencies {
  implementation(project(":engine:api:server"))
  implementation(project(":common:std"))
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

tasks.test {
  dependsOn(tasks.named("setupPytorchVenv"))
  systemProperty(
    "pytorch.test.venv",
    rootProject.layout.buildDirectory.dir("pytorch-test-venv").get().asFile.absolutePath
  )
}
