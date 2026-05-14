package org.jetbrains.ifed.engine.pytorch.common

import java.security.MessageDigest
import org.tomlj.Toml

data class DependencySpec(val name: String, val constraint: String, val raw: String)

data class TaskDependencies(val catalogPins: Map<String, String>, val extras: List<DependencySpec>)

object Pyproject {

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
    val extraLines = mutableListOf<String>()
    for (raw in deps) {
      val spec = parsePep508(raw)
      if (!catalog.containsKey(spec.name)) {
        extraLines.add(raw)
      }
    }
    val catalogLines = catalog.entries.sortedBy { it.key }.map { (name, version) ->
      "    \"$name==$version\","
    }

    val startMarker = "# IFED:CATALOG-START"
    val endMarker = "# IFED:CATALOG-END"
    val startIdx = content.indexOf(startMarker)
    val endIdx = content.indexOf(endMarker)

    if (startIdx >= 0 && endIdx >= 0) {
      val endOfEndMarker = endIdx + endMarker.length
      val catalogBlock = buildString {
        appendLine(startMarker)
        for (line in catalogLines) appendLine(line)
        append(endMarker)
      }
      return content.substring(0, startIdx) + catalogBlock + content.substring(endOfEndMarker)
    }

    return rewriteDependenciesList(content, catalog, extraLines)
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
    for ((name, requiredVersion) in catalog) {
      val pinned = deps.catalogPins[name]
      check(pinned != null) {
        "Package '$name' is missing from pyproject.toml but server '$serverAlias' requires it. " +
          "Run: ifed task sync <dir> --server $serverAlias"
      }
      val actual = pinned.removePrefix("==")
      check(actual == requiredVersion) {
        "Package '$name' has version $actual but server '$serverAlias' requires $requiredVersion. " +
          "Run: ifed task sync <dir> --server $serverAlias"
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
    val result = Toml.parse(content)
    val deps = result.getArray("project.dependencies") ?: return emptyList()
    return (0 until deps.size()).map { deps.getString(it) }
  }

  // Parses a PEP 508-style specifier into normalized name + constraint
  private fun parsePep508(raw: String): DependencySpec {
    val trimmed = raw.trim()
    // Split at first version operator character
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

  private fun rewriteDependenciesList(
    content: String,
    catalog: Map<String, String>,
    extraLines: List<String>,
  ): String {
    val lines = content.lines().toMutableList()
    val depsStart = lines.indexOfFirst { it.trimStart().startsWith("dependencies") && "=" in it && "[" in it }
    if (depsStart < 0) {
      // No dependencies list found — append one at end of [project] section
      val projectIdx = lines.indexOfFirst { it.trim() == "[project]" }
      if (projectIdx < 0) error("No [project] section found in pyproject.toml")
      val insertIdx = projectIdx + 1
      val block = buildDependenciesBlock(catalog, extraLines)
      lines.add(insertIdx, block)
      return lines.joinToString("\n")
    }

    // Find the closing bracket
    val depsEnd = findClosingBracket(lines, depsStart)
    val block = buildDependenciesBlock(catalog, extraLines)
    val replacement = block.lines()
    for (i in depsStart..depsEnd) lines.removeAt(depsStart)
    lines.addAll(depsStart, replacement)
    return lines.joinToString("\n")
  }

  private fun findClosingBracket(lines: List<String>, startLine: Int): Int {
    // The opening [ might be on the same line or deps might span multiple lines
    for (i in startLine until lines.size) {
      if (lines[i].contains("]")) return i
    }
    return lines.size - 1
  }

  private fun buildDependenciesBlock(
    catalog: Map<String, String>,
    extraLines: List<String>,
  ): String {
    val catalogEntries = catalog.entries.sortedBy { it.key }.map { (name, version) ->
      "    \"$name==$version\","
    }
    val extraEntries = extraLines.map { "    \"$it\"," }
    return buildString {
      appendLine("dependencies = [")
      appendLine("# IFED:CATALOG-START")
      for (line in catalogEntries) appendLine(line)
      appendLine("# IFED:CATALOG-END")
      for (line in extraEntries) appendLine(line)
      append("]")
    }
  }
}
