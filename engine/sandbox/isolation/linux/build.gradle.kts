plugins {
  id("buildsrc.convention.kotlin-jvm")
}

val seccompSrc = layout.projectDirectory.file("src/main/c/seccomp-exec.c")
val seccompOutDir = layout.buildDirectory.dir("generated-resources")

abstract class CompileSeccomp : DefaultTask() {
  @get:Input abstract val arch: Property<String>
  @get:Input abstract val platform: Property<String>
  @get:InputFile abstract val source: RegularFileProperty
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

sourceSets.main { resources.srcDir(seccompOutDir) }
tasks.processResources { dependsOn(compileSeccompX86, compileSeccompArm) }

dependencies {
  implementation(project(":engine:sandbox:isolation:api"))
  implementation(project(":engine:sandbox:common"))
  implementation(libs.logbackClassic)

  testImplementation(kotlin("test"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.junitPlatformLauncher)
  testImplementation(libs.testcontainers)
  testImplementation(libs.testcontainersJunit)
  testImplementation(testFixtures(project(":engine:sandbox:isolation:api")))
}
