import java.io.File
import java.security.MessageDigest

plugins {
  id("buildsrc.convention.kotlin-jvm")
}

// single source of truth: schema + VERSION -> Kotlin (build-dir), C++ header + Python enums (committed, guarded)
abstract class GenerateContractTask : DefaultTask() {
  @get:InputFile
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val schemaFile: RegularFileProperty

  @get:InputFile
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val versionFile: RegularFileProperty

  @get:OutputDirectory
  @get:Optional
  abstract val kotlinOutDir: DirectoryProperty

  @get:OutputFile
  @get:Optional
  abstract val cppOutFile: RegularFileProperty

  @get:OutputFile
  @get:Optional
  abstract val pythonContractFile: RegularFileProperty

  // envelope determinants (state-blob + plan-bundle format majors + IFED header) live in versions.json
  @get:InputFile
  @get:PathSensitive(PathSensitivity.RELATIVE)
  @get:Optional
  abstract val envelopeVersionsFile: RegularFileProperty

  @Suppress("UNCHECKED_CAST")
  @TaskAction
  fun generate() {
    val schema = groovy.json.JsonSlurper().parseText(schemaFile.get().asFile.readText()) as Map<String, Any?>
    val major = versionFile.get().asFile.readText().trim().substringBefore(".").toInt()

    val props = schema["properties"] as Map<String, Any?>
    val flowProps = (props["flow"] as Map<String, Any?>)["properties"] as Map<String, Any?>
    val dtypes = ((schema["\$defs"] as Map<String, Any?>)["dtype"] as Map<String, Any?>)["enum"] as List<String>
    val dtypeHandling = schema["x-ifed-dtype-handling"] as Map<String, Map<String, Any?>>
    val evalStages = schema["x-ifed-eval-stages"] as Map<String, Any?>

    // eval-stage bounds stay: the C++ reader enforces them with no schema of its own
    val evalProps = (flowProps["evaluate"] as Map<String, Any?>)["properties"] as Map<String, Any?>
    val stageProps = evalProps["stage"] as Map<String, Any?>
    val fracProps = evalProps["dataset_frac"] as Map<String, Any?>
    val evalStageMin = stageProps["minimum"]
    val evalStageMax = stageProps["maximum"]
    val datasetFracMin = fracProps["exclusiveMinimum"]
    val datasetFracMax = fracProps["exclusiveMaximum"]

    // envelope determinants folded into the aggregate MAJOR; null when this task doesn't emit envelope consts
    val envelope = if (envelopeVersionsFile.isPresent)
      groovy.json.JsonSlurper().parseText(envelopeVersionsFile.get().asFile.readText()) as Map<String, Any?>
    else null
    val stateEnvelope = envelope?.get("state_envelope") as? Map<String, Any?>
    val stateEnvelopeMagic = stateEnvelope?.get("magic") as String?
    val stateEnvelopeMajor = (stateEnvelope?.get("major") as Number?)?.toInt()
    // layout is magic + 4-byte LE version, so the header size is derived, never authored
    val stateEnvelopeHeaderSize = stateEnvelopeMagic?.let { it.length + 4 }

    val kdoc = "// GENERATED from engine/pytorch/contract/{config.schema.json,VERSION} — do not edit; re-run :engine:pytorch:common:generateContract."

    if (kotlinOutDir.isPresent) {
      val dir = kotlinOutDir.get().asFile
      dir.mkdirs()
      File(dir, "ContractVersion.kt").writeText(buildString {
        appendLine(kdoc)
        appendLine("package org.jetbrains.ifed.engine.pytorch.common")
        appendLine()
        appendLine("object ContractVersion {")
        appendLine("  const val MAJOR: Int = $major")
        appendLine("}")
      })
      val dtypeRows = dtypes.joinToString("\n") { d ->
        val h = dtypeHandling.getValue(d)
        "    \"$d\" to DtypeHandling(DataType.${h["data_type"]}, ${h["categorical"]}),"
      }
      File(dir, "ContractEnums.kt").writeText(buildString {
        appendLine(kdoc)
        appendLine("package org.jetbrains.ifed.engine.pytorch.common")
        appendLine()
        appendLine("object ContractEnums {")
        appendLine("  data class DtypeHandling(val dataType: DataType, val categorical: Boolean)")
        appendLine()
        appendLine("  val DTYPES: Map<String, DtypeHandling> = linkedMapOf(")
        appendLine(dtypeRows)
        appendLine("  )")
        appendLine("}")
      })
    }

    if (pythonContractFile.isPresent) {
      val f = pythonContractFile.get().asFile
      f.parentFile.mkdirs()
      f.writeText(buildString {
        appendLine("# GENERATED from engine/pytorch/contract/{config.schema.json,VERSION} — do not edit; re-run :engine:pytorch:common:generateContract.")
        appendLine("CONTRACT_MAJOR = $major")
        if (envelope != null) {
          appendLine("# IFED state-blob discriminator: magic + 4-byte LE version distinguishes IFED archives from raw torch pickle bytes")
          appendLine("IFED_MAGIC = b\"$stateEnvelopeMagic\"")
          appendLine("IFED_HEADER_SIZE = $stateEnvelopeHeaderSize")
          appendLine("STATE_ENVELOPE_FORMAT_MAJOR = $stateEnvelopeMajor")
        }
      })
    }

    if (cppOutFile.isPresent) {
      val f = cppOutFile.get().asFile
      f.parentFile.mkdirs()
      fun cppArray(name: String, values: List<String>): String =
        "inline constexpr std::array<std::string_view, ${values.size}> $name = {${values.joinToString(", ") { "\"$it\"" }}};"
      f.writeText(buildString {
        appendLine("#pragma once")
        appendLine("// GENERATED from engine/pytorch/contract/{config.schema.json,VERSION} — do not edit; re-run :engine:pytorch:common:generateContract.")
        appendLine("#include <array>")
        appendLine("#include <cstddef>")
        appendLine("#include <cstdint>")
        appendLine("#include <string_view>")
        appendLine()
        appendLine("namespace ifed::pytorch::contract {")
        appendLine()
        appendLine("inline constexpr int CONTRACT_MAJOR = $major;")
        appendLine()
        if (envelope != null) {
          val magic = stateEnvelopeMagic ?: error("state_envelope.magic missing in versions.json")
          appendLine("// IFED state-blob discriminator: ${magic.length}-byte magic + 4-byte LE version distinguishes IFED archives from raw torch::jit::pickle_save bytes")
          val magicChars = magic.map { "'$it'" }.joinToString(", ")
          appendLine("inline constexpr std::array<char, ${magic.length}> TORCH_ARCHIVE_MAGIC = {$magicChars};")
          appendLine("inline constexpr uint32_t TORCH_ARCHIVE_VERSION = $stateEnvelopeMajor;")
          appendLine("inline constexpr size_t TORCH_ARCHIVE_HEADER_SIZE = $stateEnvelopeHeaderSize;")
          appendLine()
        }
        evalStages.forEach { (k, v) -> appendLine("inline constexpr int EVAL_STAGE_$k = $v;") }
        appendLine("inline constexpr int EVAL_STAGE_MIN = $evalStageMin;")
        appendLine("inline constexpr int EVAL_STAGE_MAX = $evalStageMax;")
        appendLine("inline constexpr double DATASET_FRAC_EXCLUSIVE_MIN = $datasetFracMin;")
        appendLine("inline constexpr double DATASET_FRAC_EXCLUSIVE_MAX = $datasetFracMax;")
        appendLine()
        appendLine("} // namespace ifed::pytorch::contract")
      })
    }
  }
}

val contractSchemaFile = rootProject.layout.projectDirectory.file("engine/pytorch/contract/config.schema.json")
val contractVersionFile = rootProject.layout.projectDirectory.file("engine/pytorch/contract/VERSION")
val contractKotlinDir = layout.buildDirectory.dir("generated/contract/kotlin")

val generateContractKotlin = tasks.register<GenerateContractTask>("generateContractKotlin") {
  schemaFile = contractSchemaFile
  versionFile = contractVersionFile
  envelopeVersionsFile = rootProject.layout.projectDirectory.file("engine/pytorch/contract/versions.json")
  kotlinOutDir = contractKotlinDir
}

// committed, consciously re-baselined; not wired into the normal build so the staleness guard can catch drift
val generateContractNativeSources = tasks.register<GenerateContractTask>("generateContractNativeSources") {
  schemaFile = contractSchemaFile
  versionFile = contractVersionFile
  envelopeVersionsFile = rootProject.layout.projectDirectory.file("engine/pytorch/contract/versions.json")
  cppOutFile = rootProject.layout.projectDirectory.file("engine/pytorch/agent/generated/config_enums.h")
  pythonContractFile = rootProject.layout.projectDirectory.file("engine/pytorch/python/sdk/src/ifed/_contract.py")
}

val generateContract = tasks.register("generateContract") {
  dependsOn(generateContractKotlin, generateContractNativeSources)
}

// Re-baseline the contract: regenerate the committed sources and re-pin the authored files.
// pins.json is written whole, so versions.json stays purely authored and nothing patches formatted JSON.
tasks.register("updateContract") {
  dependsOn(generateContract)
  val pinned = mapOf(
    "config.schema.json" to contractSchemaFile.asFile,
    "custom_classes.json" to rootProject.layout.projectDirectory.file("engine/pytorch/contract/custom_classes.json").asFile,
  )
  val pinsF = rootProject.layout.projectDirectory.file("engine/pytorch/contract/pins.json").asFile
  doLast {
    val body = pinned.entries.joinToString(",\n") { (name, f) ->
      val sha = MessageDigest.getInstance("SHA-256").digest(f.readBytes())
        .joinToString("") { b -> "%02x".format(b.toInt() and 0xFF) }
      "  \"$name\": \"$sha\""
    }
    pinsF.writeText("{\n$body\n}\n")
  }
}

sourceSets.main {
  java.srcDir(contractKotlinDir)
}

tasks.named("compileKotlin") {
  dependsOn(generateContractKotlin)
}

dependencies {
  api(project(":engine:api:server"))
  implementation(project(":common:std"))
  implementation(project(":common:serialize"))
  implementation(project(":dataset:api"))
  implementation(libs.jacksonModule)
  implementation(libs.jacksonToml)
  implementation(libs.networkntJsonSchema)
  implementation(libs.kotlinxCoroutines)
  implementation(libs.bundles.logging)

  testImplementation(kotlin("test"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(project(":common:safetensors"))
}


val tierNeedsVenv = extra["ifedTierNeedsVenv"] as Boolean
tasks.test {
  if (tierNeedsVenv) dependsOn(":setupPytorchVenv")
  maxHeapSize = "4g"
  systemProperty(
    "pytorch.test.venv",
    rootProject.layout.buildDirectory.dir("pytorch-test-venv").get().asFile.absolutePath
  )
}

tasks.named<Copy>("processResources") {
  exclude("**/__pycache__/**")
  // ship the authored schema on the classpath so PytorchAgentPlanBundle.validate() can load it
  from(contractSchemaFile) { into("contract") }
}
