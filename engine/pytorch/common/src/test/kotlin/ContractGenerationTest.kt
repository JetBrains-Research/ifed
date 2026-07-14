package org.jetbrains.ifed.engine.pytorch.common

import com.fasterxml.jackson.databind.JsonNode
import org.jetbrains.ifed.common.serialize.jsonMapper
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// guards the schema+VERSION -> {Kotlin, C++, Python} generators: a mismatch means someone edited one side without re-baselining
class ContractGenerationTest {
  private val rerun = "re-run :engine:pytorch:common:generateContract"

  private val contractDir: Path = repoRoot().resolve("engine/pytorch/contract")
  private val schemaPath: Path = contractDir.resolve("config.schema.json")
  private val schema: JsonNode = jsonMapper().readTree(schemaPath.toFile())
  private val major: Int = contractDir.resolve("VERSION").toFile().readText().trim().substringBefore(".").toInt()

  // order-preserving: C++/Python index into these arrays positionally, so element order is load-bearing
  private fun enumAt(vararg path: String): List<String> {
    var node = schema
    for (p in path) node = node.get(p) ?: error("schema path ${path.joinToString(".")} missing")
    return node.map { it.asText() }
  }

  private fun schemaDtypes() = enumAt("\$defs", "dtype", "enum")

  private fun intAfter(text: String, key: String): Int =
    Regex("$key = (\\d+)").find(text)?.groupValues?.get(1)?.toInt()
      ?: error("'$key = <int>' not found")

  // reassemble the C++ char-array magic literal {'I', 'F', ...} back into a string
  private fun cppMagic(text: String): String {
    val line = text.lineSequence().firstOrNull { it.contains("TORCH_ARCHIVE_MAGIC") }
      ?: error("no line containing 'TORCH_ARCHIVE_MAGIC'")
    return Regex("'(.)'").findAll(line).map { it.groupValues[1] }.joinToString("")
  }

  private fun bytesAfter(text: String, key: String): String =
    Regex("$key = b\"(.*)\"").find(text)?.groupValues?.get(1)
      ?: error("'$key = b\"...\"' not found")

  @Test
  fun `schema contract_major const equals VERSION major`() {
    val const = schema.get("properties").get("contract_major").get("const").asInt()
    assertEquals(major, const, "config.schema.json contract_major.const != VERSION major; $rerun")
  }

  @Test
  fun `generated Kotlin matches schema and VERSION`() {
    assertEquals(major, ContractVersion.MAJOR, "ContractVersion.MAJOR != VERSION major; $rerun")
    assertEquals(schemaDtypes().toSet(), ContractEnums.DTYPES.keys, "ContractEnums.DTYPES keys != schema dtype enum; $rerun")

    val handling = schema.get("x-ifed-dtype-handling")
    for (dtype in schemaDtypes()) {
      val h = handling.get(dtype)
      val row = ContractEnums.DTYPES.getValue(dtype)
      assertEquals(h.get("data_type").asText(), row.dataType.name, "ContractEnums.DTYPES[$dtype].dataType != schema; $rerun")
      assertEquals(h.get("categorical").asBoolean(), row.categorical, "ContractEnums.DTYPES[$dtype].categorical != schema; $rerun")
    }
  }

  @Test
  fun `committed Python contract matches schema and VERSION`() {
    val contract = repoRoot().resolve("engine/pytorch/python/sdk/src/ifed/_contract.py").toFile().readText()
    assertEquals(major, intAfter(contract, "CONTRACT_MAJOR"), "_contract.py CONTRACT_MAJOR != VERSION major; $rerun")

  }

  @Test
  fun `committed C++ header matches schema and VERSION`() {
    val header = repoRoot().resolve("engine/pytorch/agent/generated/config_enums.h").toFile().readText()
    assertEquals(major, intAfter(header, "CONTRACT_MAJOR"), "config_enums.h CONTRACT_MAJOR != VERSION major; $rerun")
    val evalProps = schema.get("properties").get("flow").get("properties").get("evaluate").get("properties")
    val stage = evalProps.get("stage")
    val frac = evalProps.get("dataset_frac")
    assertEquals(stage.get("minimum").asInt(), intAfter(header, "EVAL_STAGE_MIN"), "config_enums.h EVAL_STAGE_MIN != schema; $rerun")
    assertEquals(stage.get("maximum").asInt(), intAfter(header, "EVAL_STAGE_MAX"), "config_enums.h EVAL_STAGE_MAX != schema; $rerun")
    assertEquals(frac.get("exclusiveMinimum").asInt(), intAfter(header, "DATASET_FRAC_EXCLUSIVE_MIN"), "config_enums.h DATASET_FRAC_EXCLUSIVE_MIN != schema; $rerun")
    assertEquals(frac.get("exclusiveMaximum").asInt(), intAfter(header, "DATASET_FRAC_EXCLUSIVE_MAX"), "config_enums.h DATASET_FRAC_EXCLUSIVE_MAX != schema; $rerun")
  }

  // editing an authored contract file without re-baselining is the break this catches
  @Test
  fun `pins json matches the authored contract files`() {
    val pins = jsonMapper().readTree(contractDir.resolve("pins.json").toFile())
    for (name in listOf("config.schema.json", "custom_classes.json")) {
      val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(contractDir.resolve(name)))
      val actual = digest.joinToString("") { "%02x".format(it) }
      assertEquals(actual, pins.get(name)?.asText(), "pins.json entry for $name is stale; run :engine:pytorch:common:updateContract")
    }
  }

  @Test
  fun `custom_classes json abi_major equals VERSION major`() {
    val manifest = jsonMapper().readTree(contractDir.resolve("custom_classes.json").toFile())
    assertEquals(major, manifest.get("abi_major").asInt(), "custom_classes.json abi_major != VERSION major; the custom-class ABI folds into the aggregate VERSION")
  }

  @Test
  fun `versions json state envelope format major equals VERSION major`() {
    val versions = jsonMapper().readTree(contractDir.resolve("versions.json").toFile())
    assertEquals(major, versions.get("state_envelope").get("major").asInt(),
      "versions.json state_envelope.major != VERSION major; the state envelope folds into the aggregate VERSION")
  }

  @Test
  fun `committed C++ header envelope consts match versions json`() {
    val env = jsonMapper().readTree(contractDir.resolve("versions.json").toFile()).get("state_envelope")
    val header = repoRoot().resolve("engine/pytorch/agent/generated/config_enums.h").toFile().readText()
    assertEquals(env.get("magic").asText(), cppMagic(header), "config_enums.h TORCH_ARCHIVE_MAGIC != versions.json state_envelope.magic; $rerun")
    assertEquals(env.get("major").asInt(), intAfter(header, "TORCH_ARCHIVE_VERSION"), "config_enums.h TORCH_ARCHIVE_VERSION != versions.json state_envelope.major; $rerun")
    assertEquals(env.get("magic").asText().length + 4, intAfter(header, "TORCH_ARCHIVE_HEADER_SIZE"), "config_enums.h TORCH_ARCHIVE_HEADER_SIZE != magic length + 4; $rerun")
  }

  @Test
  fun `committed Python contract envelope consts match versions json`() {
    val versions = jsonMapper().readTree(contractDir.resolve("versions.json").toFile())
    val env = versions.get("state_envelope")
    val contract = repoRoot().resolve("engine/pytorch/python/sdk/src/ifed/_contract.py").toFile().readText()
    assertEquals(env.get("magic").asText(), bytesAfter(contract, "IFED_MAGIC"), "_contract.py IFED_MAGIC != versions.json state_envelope.magic; $rerun")
    assertEquals(env.get("magic").asText().length + 4, intAfter(contract, "IFED_HEADER_SIZE"), "_contract.py IFED_HEADER_SIZE != magic length + 4; $rerun")
    assertEquals(env.get("major").asInt(), intAfter(contract, "STATE_ENVELOPE_FORMAT_MAJOR"), "_contract.py STATE_ENVELOPE_FORMAT_MAJOR != versions.json state_envelope.major; $rerun")
  }
}
