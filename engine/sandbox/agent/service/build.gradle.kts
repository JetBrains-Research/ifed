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
  val planFile = diagDir.resolve("pytorch-diag-plan.py")
  val compileScript = diagDir.resolve("compile_diagnostic.py")
  val compilePlanPy = project(":engine:pytorch:common").file("src/main/resources/compile_plan.py")
  val ifedPy = project(":engine:pytorch:common").file("src/main/resources/ifed.py")
  val outputDir = layout.buildDirectory.dir("generated-resources/diagnostic")
  val planZip = outputDir.map { it.file("pytorch-diag-plan.zip") }
  val statePt = outputDir.map { it.file("input-state.pt") }

  inputs.files(planFile, compileScript, compilePlanPy, ifedPy)
  outputs.files(planZip, statePt)

  // Find Python venv: prefer ~/.ifed/pytorch/venv, fall back to system python3
  val userVenv = file(System.getProperty("user.home") + "/.ifed/pytorch/venv")
  val python = if (userVenv.resolve("bin/python").exists()) {
    userVenv.resolve("bin/python").absolutePath
  } else {
    "python3"
  }

  doFirst {
    outputDir.get().asFile.mkdirs()
    // Symlink ifed.py next to plan so compile_plan.py and compile_diagnostic.py
    // can find it via PYTHONPATH.
    val ifedLink = diagDir.resolve("ifed.py")
    if (!ifedLink.exists()) {
      ifedLink.writeText(ifedPy.readText())
    }
  }

  commandLine(
    python,
    compileScript.absolutePath,
    planFile.absolutePath,
    compilePlanPy.absolutePath,
    outputDir.get().asFile.absolutePath,
  )

  // compile_plan.py needs ifed.py on PYTHONPATH (same dir as plan.py).
  environment("PYTHONPATH", diagDir.absolutePath)

  // Suppress diagnostic compilation output; use temp files to stay configuration-cache safe
  val stderrFile = layout.buildDirectory.file("tmp/pytorch-diag-stderr.txt")
  val stdoutFile = layout.buildDirectory.file("tmp/pytorch-diag-stdout.txt")
  isIgnoreExitValue = true

  doFirst {
    stderrFile.get().asFile.parentFile.mkdirs()
    standardOutput = stderrFile.get().asFile.outputStream()
    errorOutput = stdoutFile.get().asFile.outputStream()
  }

  doLast {
    // Clean up temporary file copies regardless of exit code so a failed
    // build doesn't leave them lingering in the source tree.
    diagDir.resolve("ifed.py").delete()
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
