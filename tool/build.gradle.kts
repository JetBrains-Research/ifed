import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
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

val agentAbiVersion: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}

dependencies {
  implementation(libs.kotlinxCli)
  implementation(libs.kotlinxCoroutines)
  implementation(libs.bundles.jackson)
  implementation(libs.jacksonToml)
  implementation(libs.bundles.ktorClient)
  implementation(libs.bundles.ktorServer)
  implementation(project(":common:server"))
  implementation(project(":common:telemetry"))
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
  implementation(project(":executor:api"))
  implementation(project(":meter:core"))
  implementation(project(":meter:api:temporal"))
  implementation(project(":engine:factory:sandbox:server"))
  implementation(project(":engine:factory:sandbox:agent"))
  implementation(project(":agent:factory"))
  implementation(project(":agent:core"))
  implementation(project(":agent:hive"))
  implementation(project(":dataset:common"))
  implementation(project(":dataset:chronicleQueue"))
  implementation(project(":common:serialize"))
  implementation(project(":common:std"))
  implementation(project(":common:pyruntime"))
  implementation(project(":artifactStorage:factory"))
  implementation(project(":engine:kotlin:common"))
  implementation(project(":engine:pytorch:common"))
  implementation(project(":engine:pytorch:server"))
  implementation(project(":common:safetensors"))
  bridgeVersion(project(path = ":engine:pytorch:agent", configuration = "bridgeVersionElements"))
  agentAbiVersion(project(path = ":engine:pytorch:agent", configuration = "agentAbiVersionElements"))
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

// Lay out a test-only IFED pytorch home whose executor venv points at the build venv.
val preparePytorchTestHome by tasks.registering {
  dependsOn(rootProject.tasks.named("setupPytorchVenv"))
  val testVenv = rootProject.layout.buildDirectory.dir("pytorch-test-venv")
  val testHome = layout.buildDirectory.dir("pytorch-test-home")
  inputs.property("venvPath", testVenv.map { it.asFile.absolutePath })
  val ready = testHome.map { it.file("ready") }
  outputs.file(ready)
  outputs.upToDateWhen {
    val link = testHome.get().asFile.toPath().resolve("env/sim/executor/venv")
    Files.isSymbolicLink(link) && Files.readSymbolicLink(link) == testVenv.get().asFile.toPath().toAbsolutePath()
  }
  doLast {
    val homeDir = testHome.get().asFile
    homeDir.mkdirs()
    val venvLink = homeDir.toPath().resolve("env/sim/executor/venv")
    venvLink.parent.toFile().mkdirs()
    val target = testVenv.get().asFile.toPath().toAbsolutePath()
    // Recreate the symlink so the link target stays correct even if directory paths shift.
    if (Files.isSymbolicLink(venvLink) || venvLink.toFile().isFile) {
      Files.deleteIfExists(venvLink)
    } else {
      venvLink.toFile().deleteRecursively()
    }
    Files.createSymbolicLink(venvLink, target)
    ready.get().asFile.writeText(target.toString())
  }
}

tasks.register("setupPytorchTestHome") {
  dependsOn(preparePytorchTestHome)
}

val tierNeedsVenv = extra["ifedTierNeedsVenv"] as Boolean
val tierNeedsNative = extra["ifedTierNeedsNative"] as Boolean
tasks.withType<Test> {
  maxParallelForks = 2
  if (tierNeedsVenv) {
    dependsOn(rootProject.tasks.named("setupPytorchVenv"))
    dependsOn(preparePytorchTestHome)
    // A scaffolded task's own venv resolves `ifed` by version, which the index may not have yet.
    dependsOn(rootProject.tasks.named("buildPytorchWheels"), rootProject.tasks.named("buildPytorchAgentAbiWheel"))
    environment("UV_FIND_LINKS", rootProject.file("engine/pytorch/python/dist").absolutePath)
    // Resolve public dependencies before the scaffold's private index, with CPU PyTorch first.
    environment("UV_INDEX", "https://download.pytorch.org/whl/cpu https://pypi.org/simple")
  }
  if (tierNeedsNative) dependsOn(":engine:pytorch:agent:copyLibtorchDeps")
  systemProperty(
    "pytorch.test.venv",
    rootProject.layout.buildDirectory.dir("pytorch-test-venv").get().asFile.absolutePath
  )
  // Compile plans against the repo's own SDK and compiler rather than the task's published
  // pins, so tests cover engine changes before they are published.
  environment(
    "IFED_PYTHON_VENV",
    rootProject.layout.buildDirectory.dir("pytorch-test-venv").get().asFile.absolutePath
  )
  // Production code resolves the venv via PytorchPaths.IFED_PYTORCH_HOME which
  // honors `ifed.pytorch.home`; pointing it at the test home isolates tests
  // from the developer's real PyTorch tool cache, which can have API drift.
  systemProperty(
    "ifed.pytorch.home",
    layout.buildDirectory.dir("pytorch-test-home").get().asFile.absolutePath
  )
  systemProperty(
    "pytorch.native.libs",
    project(":engine:pytorch:agent").layout.buildDirectory.dir("native-libs").get().asFile.absolutePath
  )
  // Simulator reads this with System.getenv, and the CLI subprocess inherits the worker's env.
  environment(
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
  val sdkVersionFile = outputDir.map { it.file("ifed-version.txt") }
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
  from(rootProject.file("engine/pytorch/python/scaffold-task")) {
    exclude("__pycache__/**")
  }
  into(layout.projectDirectory.dir("src/main/resources/templates/pytorch"))
}

tasks.processResources {
  dependsOn(generateBuildInfo, syncPytorchTemplates)
  exclude("templates/pytorch/**/__pycache__/**", "templates/pytorch/**/*.pyc")
  from(generateBuildInfo)
  from(bridgeVersion)
  from(agentAbiVersion)
}

// logback.xml is excluded from the fat jar, then re-added afterwards.
val addLogbackToShadowJar by tasks.registering(Exec::class) {
  dependsOn(tasks.shadowJar)
  val jarFile = tasks.shadowJar.get().archiveFile.get().asFile
  val logbackDir = file("src/main/resources")
  workingDir = logbackDir
  commandLine("jar", "uf", jarFile.absolutePath, "logback.xml")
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

  finalizedBy(addLogbackToShadowJar)
}

val thirdPartyRuntimeArtifacts = configurations.runtimeClasspath.get().incoming.artifactView {
  componentFilter { it is ModuleComponentIdentifier }
}.artifacts

tasks.register("writeThirdPartyRuntimeInventory") {
  notCompatibleWithConfigurationCache("Reads resolved module metadata for release review")
  val outputFile = layout.buildDirectory.file("reports/third-party-runtime.txt")
  outputs.file(outputFile)
  doLast {
    val coordinates = thirdPartyRuntimeArtifacts.artifacts.mapNotNull { artifact ->
      (artifact.id.componentIdentifier as? ModuleComponentIdentifier)?.let { "${it.group}:${it.module}:${it.version}" }
    }.distinct().sorted()
    outputFile.get().asFile.apply {
      parentFile.mkdirs()
      writeText(coordinates.joinToString("\n", postfix = "\n"))
    }
  }
}

val compileKotlin: KotlinCompile by tasks
compileKotlin.compilerOptions {
  freeCompilerArgs.set(listOf("-Xannotation-default-target=param-property"))
}
