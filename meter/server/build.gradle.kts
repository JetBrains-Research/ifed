import org.gradle.internal.os.OperatingSystem

plugins {
  id("buildsrc.convention.kotlin-jvm")
  application
  alias(libs.plugins.shadowJar)
}

val cppSrc = layout.projectDirectory.dir("src/main/cpp")
val nativeOutDir = layout.buildDirectory.dir("generated-resources")

// --- Meter-side native build (Python embed, no libtorch) ---

@CacheableTask
abstract class CompileMeterBridgeLinux : DefaultTask() {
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
    val debArch = platform.get().substringAfterLast("/")
    val process = ProcessBuilder(
      "docker", "run", "--rm", "--platform", platform.get(),
      "-v", "${sourceDir.get().asFile.absolutePath}:/src:ro",
      "-v", "${outDir.absolutePath}:/out",
      "python:3.11-slim-bookworm",
      "sh", "-c",
      "apt-get update -qq && apt-get install -y -qq g++ python3-dev openjdk-17-jdk-headless > /dev/null && " +
        "g++ -O2 -shared -fPIC -std=c++17 " +
        "-I/usr/lib/jvm/java-17-openjdk-$debArch/include " +
        "-I/usr/lib/jvm/java-17-openjdk-$debArch/include/linux " +
        "$(python3-config --includes) " +
        "-o /out/libmeter_bridge-linux-$archSuffix.so " +
        "/src/meter_jni_bridge.cpp /src/python_embed.cpp " +
        "$(python3-config --ldflags --embed)"
    ).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    val exitCode = process.waitFor()
    if (exitCode != 0) {
      throw GradleException("Failed to compile meter bridge for linux-$archSuffix:\n$output")
    }
  }
}

@CacheableTask
abstract class CompileMeterBridgeMacOS : DefaultTask() {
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
        "-o ${outDir.absolutePath}/libmeter_bridge-osx-aarch64.dylib " +
        "${sourceDir.get().asFile.absolutePath}/meter_jni_bridge.cpp " +
        "${sourceDir.get().asFile.absolutePath}/python_embed.cpp " +
        "-undefined dynamic_lookup"
    ).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    val exitCode = process.waitFor()
    if (exitCode != 0) {
      throw GradleException("Failed to compile meter bridge for osx-aarch64:\n$output")
    }
  }
}

val compileMacOS = tasks.register<CompileMeterBridgeMacOS>("compileMeterBridge_osx_aarch64") {
  sourceDir = cppSrc
  outputDir = nativeOutDir
}

val compileLinuxX86 = tasks.register<CompileMeterBridgeLinux>("compileMeterBridge_linux_x86_64") {
  arch = "x86_64"
  platform = "linux/amd64"
  sourceDir = cppSrc
  outputDir = nativeOutDir
}

val compileLinuxArm = tasks.register<CompileMeterBridgeLinux>("compileMeterBridge_linux_aarch64") {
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
  implementation(libs.bundles.ktorServer)
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(libs.bundles.logging)
  implementation(project(":common:worker"))
  implementation(project(":common:std"))
  implementation(project(":common:pyruntime"))
  implementation(project(":meter:api:temporal"))
  api(project(":meter:core"))

  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.jacksonModule)
  testImplementation(project(":artifactStorage:factory"))
  testImplementation(libs.sqliteJdbc)
  testRuntimeOnly(libs.junitPlatformLauncher)
}

val needsMeterVenv = extra["ifedTierNeedsMeterVenv"] as Boolean
tasks.test {
  // embedded CPython reads TRACKIO_WRITE_TOKEN from os.environ at startup; the JVM can't set its own env at runtime
  environment("TRACKIO_WRITE_TOKEN", "ifed-meter-test-token")
  if (needsMeterVenv) {
    dependsOn(rootProject.tasks.named("setupMeterVenv"))
    val testVenvDir = rootProject.layout.buildDirectory.dir("meter-test-venv").get().asFile
    systemProperty("meter.test.venv", testVenvDir.absolutePath)
    // Track the venv so a rebuilt env re-runs tests instead of coasting up-to-date.
    inputs.files(rootProject.fileTree(testVenvDir) { exclude("**/__pycache__/**", "**/*.pyc") })
      .withPropertyName("meterTestVenv")
      .withPathSensitivity(PathSensitivity.RELATIVE)
  }
}

val main = "org.jetbrains.ifed.meter.service.MainKt"
application {
  mainClass.set(main)
}

tasks.shadowJar {
  archiveClassifier.set("all")
  duplicatesStrategy = DuplicatesStrategy.INCLUDE
  mergeServiceFiles()
  manifest {
    attributes(mapOf("Main-Class" to main))
  }
}
