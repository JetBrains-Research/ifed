import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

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

val compilePytorchDiagnosticPlan by tasks.registering {
  val planSource = rootProject.file("engine/pytorch/python/templates/diag_plan.py")
  val workDir = layout.buildDirectory.dir("tmp/diag-compile")
  val outputDir = layout.buildDirectory.dir("generated-resources/diagnostic")
  val planZip = outputDir.map { it.file("pytorch-diag-plan.zip") }
  val statePt = outputDir.map { it.file("input-state.pt") }

  inputs.file(planSource)
  outputs.files(planZip, statePt)

  val testVenv = rootProject.layout.buildDirectory.dir("pytorch-test-venv").get().asFile
  val userVenv = file(System.getProperty("user.home") + "/.ifed/pytorch/venv")
  val python = when {
    testVenv.resolve("bin/python").exists() -> testVenv.resolve("bin/python").absolutePath
    userVenv.resolve("bin/python").exists() -> userVenv.resolve("bin/python").absolutePath
    else -> "python3"
  }

  val pythonPackagesDir = rootProject.file("engine/pytorch/python")

  fun py(vararg args: String): String {
    val pb = ProcessBuilder(python, *args).redirectErrorStream(true)
    pb.environment()["PIP_NO_INDEX"] = "false"
    val proc = pb.start()
    val output = proc.inputStream.bufferedReader().readText()
    if (proc.waitFor() != 0) error("Python command failed:\n$output")
    return output
  }

  doLast {
    val pkgDir = pythonPackagesDir.absolutePath
    for (pkg in listOf("sdk", "compiler", "runtime/server")) {
      py("-m", "pip", "install", "--no-deps", "-q", "--break-system-packages", "$pkgDir/$pkg")
    }

    val work = workDir.get().asFile.also { it.mkdirs() }
    val out = outputDir.get().asFile.also { it.mkdirs() }
    val planCopy = File(work, "plan.py").also { planSource.copyTo(it, overwrite = true) }

    val modelPt = File(work, "model.pt")
    val modelClass = File(work, "model_class.txt")
    val configJson = File(work, "config.json")
    val weightsSt = File(work, "weights.safetensors")

    // 1. Compile
    py("-m", "ifed_compiler",
      planCopy.absolutePath, modelPt.absolutePath, modelClass.absolutePath,
      "--extract-config", configJson.absolutePath,
      "--export-weights", weightsSt.absolutePath)

    // 2. Zip model.pt + config.json (pure Kotlin)
    val zipFile = planZip.get().asFile
    ZipOutputStream(zipFile.outputStream()).use { zos ->
      for ((name, src) in mapOf("model.pt" to modelPt, "config.json" to configJson)) {
        zos.putNextEntry(ZipEntry(name))
        src.inputStream().use { it.copyTo(zos) }
        zos.closeEntry()
      }
    }

    // 3. Create initial agent state from model weights
    val stateFile = statePt.get().asFile
    py("-c", """
import torch, importlib.util, sys
from safetensors.torch import load_file
from ifed_server.state import _make_wrapper_class
plan_spec = importlib.util.spec_from_file_location('plan', '${planCopy.absolutePath}')
plan = importlib.util.module_from_spec(plan_spec)
sys.modules['plan'] = plan
plan_spec.loader.exec_module(plan)
params = load_file('${weightsSt.absolutePath}')
state = plan.AgentState(params=params, metrics={})
wrapper_cls = _make_wrapper_class(plan.AgentState, plan)
scripted = torch.jit.script(wrapper_cls(state))
torch.jit.save(scripted, '${stateFile.absolutePath}')
""".trimIndent())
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
