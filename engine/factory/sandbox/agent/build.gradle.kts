plugins {
  id("buildsrc.convention.kotlin-jvm")
  alias(libs.plugins.kotlinPluginSerialization)
}

val workerJar by configurations.creating {
  isCanBeResolved = true
  isCanBeConsumed = false
}

val seccompSrc = layout.projectDirectory.file("../../../sandbox/isolation/linux/src/main/c/seccomp-exec.c")
val seccompLockSrc = layout.projectDirectory.file("../../../sandbox/isolation/linux/src/main/c/seccomp-lock.c")
val seccompOutDir = layout.buildDirectory.dir("generated-resources")

@CacheableTask
abstract class CompileSeccomp : DefaultTask() {
  @get:Input abstract val arch: Property<String>
  @get:Input abstract val platform: Property<String>
  @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val source: RegularFileProperty
  @get:OutputDirectory abstract val outputDir: DirectoryProperty

  @TaskAction
  fun compile() {
    val outDir = outputDir.get().asFile
    outDir.mkdirs()
    val process = ProcessBuilder(
      "docker", "run", "--rm", "--platform", platform.get(),
      "-v", "${source.get().asFile.absolutePath}:/src/seccomp-exec.c:ro",
      "-v", "${outDir.absolutePath}:/out",
      "alpine:3",
      "sh", "-c",
      "apk add --no-cache gcc musl-dev linux-headers && " +
        "cc -O2 -static -o /out/seccomp-exec-${arch.get()} /src/seccomp-exec.c"
    ).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    val exitCode = process.waitFor()
    if (exitCode != 0) {
      throw GradleException("Failed to compile seccomp-exec for ${arch.get()}:\n$output")
    }
  }
}

@CacheableTask
abstract class CompileSeccompLock : DefaultTask() {
  @get:Input abstract val arch: Property<String>
  @get:Input abstract val platform: Property<String>
  @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val source: RegularFileProperty
  @get:OutputDirectory abstract val outputDir: DirectoryProperty

  @TaskAction
  fun compile() {
    val outDir = outputDir.get().asFile
    outDir.mkdirs()
    val process = ProcessBuilder(
      "docker", "run", "--rm", "--platform", platform.get(),
      "-v", "${source.get().asFile.absolutePath}:/src/seccomp-lock.c:ro",
      "-v", "${outDir.absolutePath}:/out",
      "alpine:3",
      "sh", "-c",
      "apk add --no-cache gcc musl-dev linux-headers openjdk17-jdk && " +
        "cc -O2 -shared -fPIC -nostdlib " +
        "-I/usr/lib/jvm/java-17-openjdk/include " +
        "-I/usr/lib/jvm/java-17-openjdk/include/linux " +
        "-o /out/libseccomp_lock-${arch.get()}.so /src/seccomp-lock.c"
    ).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    val exitCode = process.waitFor()
    if (exitCode != 0) {
      throw GradleException("Failed to compile seccomp-lock for ${arch.get()}:\n$output")
    }
  }
}

val compileSeccompX86 = tasks.register<CompileSeccomp>("compileSeccomp_x86_64") {
  arch = "x86_64"
  platform = "linux/amd64"
  source = seccompSrc
  outputDir = seccompOutDir
}

val compileSeccompArm = tasks.register<CompileSeccomp>("compileSeccomp_aarch64") {
  arch = "aarch64"
  platform = "linux/arm64"
  source = seccompSrc
  outputDir = seccompOutDir
}

val compileSeccompLockX86 = tasks.register<CompileSeccompLock>("compileSeccompLock_x86_64") {
  arch = "x86_64"
  platform = "linux/amd64"
  source = seccompLockSrc
  outputDir = seccompOutDir
}

val compileSeccompLockArm = tasks.register<CompileSeccompLock>("compileSeccompLock_aarch64") {
  arch = "aarch64"
  platform = "linux/arm64"
  source = seccompLockSrc
  outputDir = seccompOutDir
}

dependencies {
  workerJar(project(path = ":engine:sandbox:agent:service", configuration = "shadow"))
  api(project(":engine:api:common"))
  api(project(":engine:api:agent"))
  api(project(":engine:sandbox:isolation:api"))
  implementation(project(":engine:sandbox:isolation:macos"))
  implementation(project(":engine:sandbox:isolation:linux"))
  api(project(":engine:sandbox:pool"))
  implementation(project(":engine:sandbox:api"))
  implementation(project(":engine:sandbox:common"))
  implementation(project(":engine:sandbox:agent:proxy"))
  implementation(libs.kotlinxSerializationProto)
  implementation(libs.protobuf)

  testImplementation(kotlin("test"))
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(project(":tool"))
  testImplementation(project(":engine:kotlin:common"))
  testImplementation(testFixtures(project(":engine:kotlin:common")))
  testImplementation(project(":dataset:common"))
  testImplementation(project(":dataset:chronicleQueue"))
}

val pytorchNativeDir = project(":engine:pytorch:agent")
  .layout.buildDirectory.dir("native-libs").get().asFile

tasks.test {
  jvmArgs(
    "--add-exports=java.base/jdk.internal.ref=ALL-UNNAMED",
    "--add-exports=java.base/sun.nio.ch=ALL-UNNAMED",
    "--add-exports=jdk.unsupported/sun.misc=ALL-UNNAMED",
    "--add-opens=java.base/java.lang=ALL-UNNAMED",
    "--add-opens=java.base/java.lang.reflect=ALL-UNNAMED",
    "--add-opens=java.base/java.io=ALL-UNNAMED",
    "--add-opens=java.base/java.util=ALL-UNNAMED"
  )
  systemProperty("pytorch.agent.bridge.path", pytorchNativeDir.absolutePath)
}

sourceSets.main { resources.srcDir(seccompOutDir) }
tasks.processResources {
  dependsOn(compileSeccompX86, compileSeccompArm, compileSeccompLockX86, compileSeccompLockArm)
  from(workerJar) {
    into("embedded")
    rename { "agent-worker.jar" }
  }
}
