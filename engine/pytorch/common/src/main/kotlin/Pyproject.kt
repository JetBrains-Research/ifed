package org.jetbrains.ifed.engine.pytorch.common

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.toml.TomlFactory
import java.security.MessageDigest

data class DependencySpec(val name: String, val constraint: String, val raw: String)

data class TaskDependencies(val catalogPins: Map<String, String>, val extras: List<DependencySpec>)

object Pyproject {
  private val reader = ObjectMapper(TomlFactory())
  fun parse(content: String, catalog: Map<String, String>): TaskDependencies {
    val deps = extractDependencies(content)
    val catalogPins = mutableMapOf<String, String>()
    val extras = mutableListOf<DependencySpec>()
    for (raw in deps) {
      val spec = parsePep508(raw)
      if (catalog.containsKey(spec.name)) {
        catalogPins[spec.name] = spec.constraint
      } else {
        extras.add(spec)
      }
    }
    return TaskDependencies(catalogPins, extras)
  }

  fun reconcile(content: String, catalog: Map<String, String>): String {
    val deps = extractDependencies(content)
    var result = content
    for (raw in deps) {
      val spec = parsePep508(raw)
      val catalogVersion = catalog[spec.name] ?: continue
      val originalName = raw.substring(0, raw.length - spec.constraint.length).trim()
      val updated = "$originalName==$catalogVersion"
      if (updated != raw) {
        result = result.replace("\"$raw\"", "\"$updated\"")
      }
    }
    return result
  }

  fun validateAgainstCatalog(
    deps: TaskDependencies,
    catalog: Map<String, String>,
    serverAlias: String,
  ) {
    for ((name, _) in deps.extras.map { it.name to it.constraint }) {
      check(!catalog.containsKey(name)) {
        "Extra dependency '$name' shadows catalog entry on server '$serverAlias'. " +
          "Remove it from [project.dependencies]."
      }
    }
    for ((name, pinned) in deps.catalogPins) {
      val requiredVersion = catalog[name] ?: continue
      val actual = pinned.removePrefix("==")
      check(actual == requiredVersion) {
        "Package '$name' has version $actual but server '$serverAlias' requires $requiredVersion. " +
          "Update pyproject.toml to match the '$serverAlias' catalog."
      }
    }
  }

  fun parseDependencies(content: String): Map<String, String> {
    val deps = extractDependencies(content)
    return deps.mapNotNull { raw ->
      val spec = parsePep508(raw)
      if (!spec.constraint.startsWith("==")) return@mapNotNull null
      val version = spec.constraint.removePrefix("==").trim()
      spec.name to version
    }.toMap()
  }

  fun normalize(content: String): String {
    val deps = extractDependencies(content)
    val normalized = deps.map { raw ->
      val spec = parsePep508(raw)
      val c = spec.constraint.replace(" ", "")
      if (c.isEmpty()) spec.name else "${spec.name}$c"
    }.sorted()
    return normalized.joinToString("\n")
  }

  fun taskEnvironmentKey(content: String): String {
    val canonical = normalize(content)
    val digest = MessageDigest.getInstance("SHA-256")
    val hash = digest.digest(canonical.toByteArray(Charsets.UTF_8))
    return hash.joinToString("") { "%02x".format(it) }
  }

  private fun extractDependencies(content: String): List<String> {
    val tree = reader.readTree(content)
    val deps = tree.at("/project/dependencies") ?: return emptyList()
    if (!deps.isArray) return emptyList()
    return (0 until deps.size()).map { deps.get(it).asText() }
  }

  private fun parsePep508(raw: String): DependencySpec {
    val trimmed = raw.trim()
    val operatorIdx = trimmed.indexOfFirst { it == '=' || it == '>' || it == '<' || it == '!' || it == '~' }
    val name: String
    val constraint: String
    if (operatorIdx < 0) {
      name = normalizeName(trimmed)
      constraint = ""
    } else {
      name = normalizeName(trimmed.substring(0, operatorIdx))
      constraint = trimmed.substring(operatorIdx)
    }
    return DependencySpec(name, constraint, trimmed)
  }

  private fun normalizeName(name: String): String =
    name.trim().lowercase().replace('-', '_')
}
