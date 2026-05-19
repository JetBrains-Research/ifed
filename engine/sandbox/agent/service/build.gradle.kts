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
  val diagDir = file("src/main/resources/diagnostic")
  val canonicalPlan = rootProject.file("python/pytorch/templates/diag_plan.py")
  val planFile = diagDir.resolve("pytorch-diag-plan.py")
  val compileScript = diagDir.resolve("compile_diagnostic.py")
  val outputDir = layout.buildDirectory.dir("generated-resources/diagnostic")
  val planZip = outputDir.map { it.file("pytorch-diag-plan.zip") }
  val statePt = outputDir.map { it.file("input-state.pt") }

  inputs.files(canonicalPlan, compileScript)
  outputs.files(planZip, statePt)

  val userVenv = file(System.getProperty("user.home") + "/.ifed/pytorch/venv")
  val python = if (userVenv.resolve("bin/python").exists()) {
    userVenv.resolve("bin/python").absolutePath
  } else {
    "python3"
  }

  doFirst {
    outputDir.get().asFile.mkdirs()
    canonicalPlan.copyTo(planFile, overwrite = true)
  }

  commandLine(
    python,
    compileScript.absolutePath,
    planFile.absolutePath,
    outputDir.get().asFile.absolutePath,
  )

  val stderrFile = layout.buildDirectory.file("tmp/pytorch-diag-stderr.txt")
  val stdoutFile = layout.buildDirectory.file("tmp/pytorch-diag-stdout.txt")
  isIgnoreExitValue = true

  doFirst {
    stderrFile.get().asFile.parentFile.mkdirs()
    standardOutput = stderrFile.get().asFile.outputStream()
    errorOutput = stdoutFile.get().asFile.outputStream()
  }

  doLast {
    val exitCode = executionResult.get().exitValue
    if (exitCode != 0) {
      val errText = stderrFile.get().asFile.takeIf { it.exists() }?.readText().orEmpty()
      throw org.gradle.api.GradleException(
        "compilePytorchDiagnosticPlan failed (exit $exitCode):\n$errText"
      )
    }
  }
}

tasks.processResources {
  dependsOn(compileDiagnosticPlan, compilePytorchDiagnosticPlan)
  from(layout.buildDirectory.dir("generated-resources")) {
    into("")
  }
  exclude("diagnostic/*.py", "diagnostic/__pycache__/**")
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
