import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import java.nio.file.Files

plugins {
  id("buildsrc.convention.kotlin-jvm")
  application
  alias(libs.plugins.shadowJar)
}

val bridgeVersion: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}

tasks.processResources {
  from(bridgeVersion)
}

dependencies {
  implementation(libs.kotlinxCli)
  implementation(libs.kotlinxCoroutines)
  implementation(libs.bundles.jackson)
  implementation(libs.bundles.ktorClient)
  implementation(libs.bundles.ktorServer)
  implementation(project(":common:server"))
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(libs.bundles.logging)
  implementation(project(":driver:client"))
  implementation(project(":driver:server"))
  implementation(project(":driver:core"))
  implementation(project(":driver:api:temporal"))
  implementation(project(":driver:api:http"))
  implementation(project(":assigner:server"))
  implementation(project(":assigner:core"))
  implementation(project(":assigner:client"))
  implementation(project(":assigner:api:http"))
  implementation(project(":executor:server"))
  implementation(project(":executor:core"))
  implementation(project(":executor:client"))
  implementation(project(":executor:api"))
  implementation(project(":engine:factory:sandbox:server"))
  implementation(project(":engine:factory:sandbox:agent"))
  implementation(project(":agent:factory"))
  implementation(project(":agent:core"))
  implementation(project(":agent:hive"))
  implementation(project(":dataset:common"))
  implementation(project(":dataset:chronicleQueue"))
  implementation(project(":common:serialize"))
  implementation(project(":common:std"))
  implementation(project(":artifactStorage:factory"))
  implementation(project(":engine:kotlin:common"))
  implementation(project(":engine:pytorch:common"))
  implementation(project(":engine:pytorch:server"))
  implementation(project(":common:safetensors"))
  bridgeVersion(project(path = ":engine:pytorch:agent", configuration = "bridgeVersionElements"))
  implementation(kotlin("compiler-embeddable"))
  implementation(platform(libs.gcloudBom))
  implementation(libs.gcloudLogging)
  implementation(libs.temporal)
  implementation(libs.temporalTesting)
  implementation(libs.temporalTestServer)
  implementation(libs.mordant)

  testImplementation(kotlin("test"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testRuntimeOnly(libs.junitPlatformLauncher)
}

// Lay out a test-only IFED pytorch home directory whose `venv` entry points
// at the build-managed test venv. PytorchPaths.IFED_PYTORCH_HOME honors the
// `ifed.pytorch.home` system property, which we set on the test task below.
// This isolates tool tests from the developer's real `~/.ifed/pytorch/venv`.
//
// We also pre-populate `.source` with a sentinel URL so that PytorchVenvSetup,
// when invoked by the scaffolding code under test (`task pytorch`), sees the
// venv as up-to-date and skips the destructive reinstall path that would
// otherwise wipe the test venv. ifed.py is also pre-staged into site-packages
// so that the venv is fully self-sufficient without needing the catalog server.
val setupPytorchTestHome by tasks.registering {
  dependsOn(rootProject.tasks.named("setupPytorchVenv"))
  val testVenv = rootProject.layout.buildDirectory.dir("pytorch-test-venv")
  val testHome = layout.buildDirectory.dir("pytorch-test-home")
  val pythonPackagesDir = rootProject.file("engine/pytorch/python")
  inputs.dir(testVenv)
  inputs.dir(pythonPackagesDir)
  outputs.dir(testHome)
  doLast {
    val homeDir = testHome.get().asFile
    homeDir.mkdirs()
    val venvLink = homeDir.toPath().resolve("venv")
    val target = testVenv.get().asFile.toPath().toAbsolutePath()
    // Recreate the symlink so the link target stays correct even if directory paths shift.
    Files.deleteIfExists(venvLink)
    Files.createSymbolicLink(venvLink, target)
    homeDir.toPath().resolve(".source").toFile().writeText("https://ifed.jbf.app")
    // Stage cache/prod so PytorchVenvCache.ensureCache sees bin/python + matching
    // .source and short-circuits (no network needed during tests).
    val cacheDir = homeDir.toPath().resolve("cache").resolve("prod")
    cacheDir.toFile().mkdirs()
    // Symlink bin/ and lib/ from the test venv into cache/prod
    for (name in listOf("bin", "lib", "include", "pyvenv.cfg")) {
      val src = target.resolve(name)
      if (src.toFile().exists()) {
        val link = cacheDir.resolve(name)
        Files.deleteIfExists(link)
        Files.createSymbolicLink(link, src)
      }
    }
    cacheDir.resolve(".source").toFile().writeText("https://ifed.jbf.app")
    // Stage tool venv as symlink to test venv (has jinja2 etc. pre-installed)
    val toolLink = homeDir.toPath().resolve("tool")
    Files.deleteIfExists(toolLink)
    Files.createSymbolicLink(toolLink, target)
    val python = target.resolve("bin/python").toString()
    val pkgDir = pythonPackagesDir.absolutePath
    for (pkg in listOf("sdk", "compiler", "runtime/server", "runtime/agent", "player")) {
      val proc = ProcessBuilder(python, "-m", "pip", "install", "--no-deps", "-q", "$pkgDir/$pkg")
        .redirectErrorStream(true).start()
      val out = proc.inputStream.bufferedReader().readText()
      if (proc.waitFor() != 0) error("pip install $pkg failed:\n$out")
    }
  }
}

tasks.withType<Test> {
  maxParallelForks = 2
  dependsOn(rootProject.tasks.named("setupPytorchVenv"))
  dependsOn(setupPytorchTestHome)
  dependsOn(":engine:pytorch:agent:copyLibtorchDeps")
  systemProperty(
    "pytorch.test.venv",
    rootProject.layout.buildDirectory.dir("pytorch-test-venv").get().asFile.absolutePath
  )
  // Production code resolves the venv via PytorchPaths.IFED_PYTORCH_HOME which
  // honors `ifed.pytorch.home`; pointing it at the test home isolates tests
  // from the developer's real `~/.ifed/pytorch/venv` (which can have API drift).
  systemProperty(
    "ifed.pytorch.home",
    layout.buildDirectory.dir("pytorch-test-home").get().asFile.absolutePath
  )
  systemProperty(
    "pytorch.native.libs",
    project(":engine:pytorch:agent").layout.buildDirectory.dir("native-libs").get().asFile.absolutePath
  )
  systemProperty(
    "IFED_BRIDGE_PATH",
    project(":engine:pytorch:agent").layout.buildDirectory.dir("native-libs").get().asFile.absolutePath
  )
  systemProperty(
    "pytorch.bridge.version",
    project(":engine:pytorch:agent").layout.buildDirectory.file("generated-resources/bridge-version.txt")
      .get().asFile.absolutePath
  )
  dependsOn(":engine:pytorch:agent:computeBridgeVersion")
  jvmArgs(
    "--add-opens", "java.base/java.lang=ALL-UNNAMED",
    "--add-opens", "java.base/java.lang.reflect=ALL-UNNAMED",
    "--add-opens", "java.base/java.io=ALL-UNNAMED",
    "--add-opens", "java.base/java.nio=ALL-UNNAMED",
    "--add-opens", "java.base/sun.nio.ch=ALL-UNNAMED",
    "--add-opens", "java.base/java.util=ALL-UNNAMED",
    "--add-exports", "java.base/jdk.internal.ref=ALL-UNNAMED",
  )
}

val main = "org.jetbrains.ifed.tool.MainKt"
application {
  mainClass.set(main)
}

val generateBuildInfo by tasks.registering {
  val outputDir = layout.buildDirectory.dir("generated/buildInfo")
  val buildTimeFile = outputDir.map { it.file("buildTime.txt") }
  val versionFile = outputDir.map { it.file("version.txt") }
  val sdkVersionFile = outputDir.map { it.file("ifed-sdk-version.txt") }
  val sdkVersionSource = rootProject.file("engine/pytorch/python/VERSION")

  outputs.file(buildTimeFile)
  outputs.file(versionFile)
  outputs.file(sdkVersionFile)
  inputs.file(sdkVersionSource)

  // Use git HEAD as input so the task only reruns when the commit changes,
  // not on every build invocation (which was causing cascading jar rebuilds during tests).
  val gitHead = rootProject.file(".git/HEAD")
  if (gitHead.exists()) {
    inputs.file(gitHead)
    val ref = gitHead.readText().trim()
    if (ref.startsWith("ref: ")) {
      val refFile = rootProject.file(".git/${ref.removePrefix("ref: ")}")
      if (refFile.exists()) inputs.file(refFile)
    }
  }

  doLast {
    buildTimeFile.get().asFile.apply {
      parentFile.mkdirs()
      writeText(System.currentTimeMillis().toString())
    }

    versionFile.get().asFile.apply {
      parentFile.mkdirs()
      writeText("PENDING")
    }

    sdkVersionFile.get().asFile.apply {
      parentFile.mkdirs()
      writeText(sdkVersionSource.readText().trim())
    }
  }
}

val syncPytorchTemplates by tasks.registering(Copy::class) {
  from(rootProject.file("engine/pytorch/python/templates/scaffold_plan.py"))
  into(layout.projectDirectory.dir("src/main/resources/templates/pytorch"))
  rename("scaffold_plan.py", "plan.py")
}

tasks.processResources {
  dependsOn(generateBuildInfo, syncPytorchTemplates)
  from(generateBuildInfo)
}

tasks.shadowJar {
  archiveClassifier.set("all")
  isZip64 = true

  exclude("META-INF/*.SF")
  exclude("META-INF/*.DSA")
  exclude("META-INF/*.RSA")
  exclude("logback.xml")
  exclude("logback-test.xml")
  mergeServiceFiles()

  manifest {
    attributes(
      mapOf(
        "Main-Class" to main,
        "Add-Opens" to "java.base/java.lang java.base/java.lang.reflect java.base/java.io java.base/java.util java.base/java.nio java.base/sun.nio.ch java.base/java.nio.channels.spi",
        "Add-Exports" to "java.base/jdk.internal.ref java.base/sun.nio.ch jdk.unsupported/sun.misc"
      )
    )
  }
}

// Task to add logback.xml after shadowJar is built
val addLogbackToShadowJar by tasks.registering(Exec::class) {
  dependsOn(tasks.shadowJar)
  val jarFile = tasks.shadowJar.get().archiveFile.get().asFile
  val logbackDir = file("src/main/resources")
  workingDir = logbackDir
  commandLine("jar", "uf", jarFile.absolutePath, "logback.xml")
}

tasks.shadowJar {
  finalizedBy(addLogbackToShadowJar)
}

val compileKotlin: KotlinCompile by tasks
compileKotlin.compilerOptions {
  freeCompilerArgs.set(listOf("-Xannotation-default-target=param-property"))
}
