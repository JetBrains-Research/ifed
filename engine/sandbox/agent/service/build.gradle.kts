plugins {
  id("buildsrc.convention.kotlin-jvm")
  application
  alias(libs.plugins.shadowJar)
  alias(libs.plugins.kotlinPluginSerialization)
}

val kotlinCompilerForDiag: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}

val kotlinStdlibForDiag: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}

dependencies {
  implementation(project(":common:std"))
  implementation(project(":engine:sandbox:api"))
  implementation(project(":engine:sandbox:worker"))
  implementation(project(":engine:sandbox:common"))
  implementation(project(":engine:sandbox:isolation:linux"))
  implementation(project(":engine:sandbox:isolation:macos"))
  implementation(project(":engine:api:agent"))
  implementation(project(":engine:factory:inproc:agent"))
  implementation(project(":engine:pytorch:agent"))
  implementation(project(":engine:pytorch:common"))
  implementation(project(":dataset:api"))
  implementation(project(":dataset:chronicleQueue"))
  implementation(platform(libs.grpcBom))
  implementation(libs.bundles.protobuf)
  implementation(libs.grpcNetty)
  implementation(libs.bundles.logging)
  implementation(libs.kotlinxCli)
  implementation(libs.kotlinxSerializationProto)
  kotlinCompilerForDiag(kotlin("compiler-embeddable"))
  kotlinStdlibForDiag(kotlin("stdlib"))
}

val compileDiagnosticPlan by tasks.registering(JavaExec::class) {
  val sourceFile = file("src/main/resources/diagnostic/kotlin-plan.kt")
  val outputDir = layout.buildDirectory.dir("generated-resources/diagnostic")
  val outputJar = outputDir.map { it.file("kotlin-diag-plan.jar") }

  inputs.file(sourceFile)
  outputs.file(outputJar)

  classpath = kotlinCompilerForDiag
  mainClass.set("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler")
  args(
    sourceFile.absolutePath,
    "-d", outputJar.get().asFile.absolutePath,
    "-no-reflect",
    "-no-stdlib",
    "-classpath", kotlinStdlibForDiag.asPath
  )

  doFirst {
    outputDir.get().asFile.mkdirs()
  }
}

val compilePytorchDiagnosticPlan by tasks.registering(Exec::class) {
  // diag-task is a standalone uv project: it resolves ifed-native (and the rest)
  // from the published index — which bundles the per-platform bridge in the wheel —
  // while plan.py is used from source. No local native build is needed.
  val diagTaskDir = rootProject.file("engine/pytorch/python/diag-task")
  val planSource = diagTaskDir.resolve("plan.py")
  val diagPyproject = diagTaskDir.resolve("pyproject.toml")
  val outputDir = layout.buildDirectory.dir("generated-resources/diagnostic")
  val planZip = outputDir.map { it.file("pytorch-diag-plan.zip") }
  val statePt = outputDir.map { it.file("input-state.pt") }

  inputs.file(planSource)
  inputs.file(diagPyproject)
  outputs.files(planZip, statePt)

  workingDir = diagTaskDir
  environment("UV_NO_PROGRESS", "1")
  commandLine(
    "uv", "run", "python", planSource.absolutePath, "compile", outputDir.get().asFile.absolutePath,
  )

  doFirst {
    outputDir.get().asFile.mkdirs()
  }
}

tasks.processResources {
  dependsOn(compileDiagnosticPlan, compilePytorchDiagnosticPlan)
  from(layout.buildDirectory.dir("generated-resources")) {
    into("")
  }
  exclude("diagnostic/__pycache__/**")
  duplicatesStrategy = DuplicatesStrategy.INCLUDE
}

val main = "org.jetbrains.ifed.engine.sandbox.agent.service.MainKt"
application {
  mainClass.set(main)
}

tasks.jar {
  manifest {
    attributes(mapOf("Main-Class" to main))
  }
}

tasks.shadowJar {
  archiveClassifier.set("all")
  manifest {
    attributes(mapOf("Main-Class" to main))
  }
}
