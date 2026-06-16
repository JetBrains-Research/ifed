package org.jetbrains.ifed.engine.pytorch.common

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.toml.TomlFactory
import java.security.MessageDigest

data class DependencySpec(val name: String, val constraint: String, val raw: String)

data class TaskDependencies(val catalogPins: Map<String, String>, val extras: List<DependencySpec>)

data class PipIndex(val name: String?, val url: String)

object Pyproject {
  private val reader = ObjectMapper(TomlFactory())
  const val PYPI_INDEX = "https://pypi.org/simple/"

  fun parse(content: String, catalog: Map<String, String>): TaskDependencies {
    val tree = reader.readTree(content)
    val deps = extractDependencies(tree)
    val localNames = localSourceNames(tree)
    val catalogPins = mutableMapOf<String, String>()
    val extras = mutableListOf<DependencySpec>()
    for (raw in deps) {
      val spec = parsePep508(raw)
      when {
        catalog.containsKey(spec.name) -> catalogPins[spec.name] = spec.constraint
        spec.name in localNames -> Unit // workspace/path source: shipped in the bundle, not pip-installed
        else -> extras.add(spec)
      }
    }
    return TaskDependencies(catalogPins, extras)
  }

  /** Names from `[tool.uv.sources]` resolved from a local workspace/path, normalized like [parsePep508]. */
  fun localSourceNames(content: String): Set<String> = localSourceNames(reader.readTree(content))

  private fun localSourceNames(tree: JsonNode): Set<String> {
    val sources = tree.at("/tool/uv/sources")
    if (sources.isMissingNode || !sources.isObject) return emptySet()
    val result = mutableSetOf<String>()
    val fields = sources.fields()
    while (fields.hasNext()) {
      val (name, spec) = fields.next()
      if (spec.isObject && (spec.path("workspace").asBoolean(false) || spec.has("path"))) {
        result.add(normalizeName(name))
      }
    }
    return result
  }

  fun hasWorkspaceTable(content: String): Boolean =
    !reader.readTree(content).at("/tool/uv/workspace").isMissingNode

  /** Indices declared via `[[tool.uv.index]]`. */
  fun parseIndexes(content: String): List<PipIndex> {
    val idx = reader.readTree(content).at("/tool/uv/index")
    if (idx.isMissingNode || !idx.isArray) return emptyList()
    return (0 until idx.size()).mapNotNull { i ->
      val node = idx.get(i)
      val url = node.path("url").asText("").ifEmpty { return@mapNotNull null }
      PipIndex(node.path("name").asText(null), url)
    }
  }

  /**
   * Validate the task's declared indices against an operator allow-list and return the index URLs
   * to install from. PyPI stays as the base index when the operator allows it, so public deps
   * (e.g. tabulate) resolve alongside the task's declared private indices. Fails fast on any
   * declared index outside the allow-list.
   */
  fun resolveAllowedIndexes(declared: List<PipIndex>, allowList: List<String>): List<String> {
    val allowed = allowList.map(::normalizeIndexUrl).toSet()
    for (index in declared) {
      require(normalizeIndexUrl(index.url) in allowed) {
        "Pip index '${index.name ?: index.url}' (${index.url}) is not in the operator allow-list. " +
          "Allowed indices: ${allowList.joinToString()}"
      }
    }
    val effective = LinkedHashSet<String>()
    allowList.firstOrNull { normalizeIndexUrl(it) == normalizeIndexUrl(PYPI_INDEX) }?.let { effective.add(it) }
    declared.forEach { effective.add(it.url) }
    if (effective.isEmpty()) effective.addAll(allowList)
    return effective.toList()
  }

  fun normalizeIndexUrl(url: String): String = url.trim().trimEnd('/').lowercase()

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

  private fun extractDependencies(content: String): List<String> = extractDependencies(reader.readTree(content))

  private fun extractDependencies(tree: JsonNode): List<String> {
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
