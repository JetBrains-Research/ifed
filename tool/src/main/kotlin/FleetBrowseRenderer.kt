package org.jetbrains.ifed.tool

import org.jetbrains.ifed.assigner.api.http.FleetFilter
import org.jetbrains.ifed.assigner.api.http.FleetSnapshot
import org.jetbrains.ifed.assigner.api.http.splitDatasetKey

private typealias Row = List<String>

fun renderFleet(
  filter: FleetFilter,
  snap: FleetSnapshot,
  bold: (String) -> String = { it },
): List<String> {
  val lines = mutableListOf<String>()
  val summary = filterSummary(filter)
  if (summary.isNotEmpty()) lines.add("filter: $summary")
  lines.addAll(renderAgents(snap, bold))
  val datasets = renderDatasets(snap, bold)
  if (datasets.isNotEmpty()) {
    lines.add("")
    lines.addAll(datasets)
  }
  appendReplicaWarning(snap, lines)
  return lines
}

private fun renderAgents(snap: FleetSnapshot, bold: (String) -> String): List<String> {
  val sections = listOf(
    "population" to snap.byPopulation,
    "version" to snap.byVersion,
    "engine" to snap.byEngine,
    "runtime-version" to snap.byRuntimeVersion,
    "gpu" to snap.byGpu,
    "os" to snap.byOs,
  ).filter { it.second.isNotEmpty() }

  // Each group is a rule-separated block; the dimension is named only on its first row. Total goes last.
  val groups = mutableListOf<List<Row>>()
  for ((title, counts) in sections) {
    val sorted = counts.entries.sortedWith(byCountThenKey())
    groups.add(sorted.mapIndexed { i, e -> listOf(if (i == 0) title else "", e.key, e.value.toString()) })
  }
  groups.add(listOf(listOf("total", "", snap.totalAvailable.toString())))
  return renderTable("Agents", listOf("", "Value", "Count"), groups, setOf(2), bold)
}

// Empty datasets table is omitted by the caller; here it returns empty lines when there is nothing to show.
private fun renderDatasets(snap: FleetSnapshot, bold: (String) -> String): List<String> {
  if (snap.byDataset.isEmpty()) return emptyList()
  // The Schema column earns its width only when something is missing a schema.
  val anyTruncated = snap.truncatedDatasets.any { it in snap.byDataset }
  // Names alphabetical; a name's versions follow it, count-descending, with the name written once.
  val byName = snap.byDataset.entries.groupBy { splitDatasetKey(it.key).first }.toSortedMap()
  // All dataset rows in one group so the table renders flat (no inter-row rules).
  val rows = byName.entries.flatMap { (name, entries) ->
    entries.sortedWith(byCountThenKey()).mapIndexed { i, e ->
      val row = listOf(if (i == 0) name else "", splitDatasetKey(e.key).second ?: "", e.value.toString())
      if (!anyTruncated) row else row + (if (e.key in snap.truncatedDatasets) TRUNCATED_MARKER else "")
    }
  }
  val headers = listOf("", "Version", "Count") + (if (anyTruncated) listOf("Schema") else emptyList())
  return renderTable("Datasets", headers, listOf(rows), setOf(2), bold)
}

private const val TRUNCATED_MARKER = "truncated"

// An unpinned selector (pinned == null) matches every version of that dataset.
private fun matchesSelector(key: String, name: String, pinned: String?): Boolean {
  val (n, v) = splitDatasetKey(key)
  return n == name && (pinned == null || v == pinned)
}

private fun matchingSchemas(selector: String, snap: FleetSnapshot): Map<String, Map<String, String>> {
  val (name, pinned) = splitDatasetKey(selector)
  return snap.schemas.filterKeys { matchesSelector(it, name, pinned) }
}

// Versions of `selector` whose holders reported no schema: they are absent from `schemas` by construction.
private fun truncatedVersions(selector: String, snap: FleetSnapshot): List<String> {
  val (name, pinned) = splitDatasetKey(selector)
  return snap.truncatedDatasets.filter { matchesSelector(it, name, pinned) }
    .map { splitDatasetKey(it).second ?: "" }
    .sorted()
}

private fun truncatedNotice(selector: String, versions: List<String>): List<String> = listOf(
  "${splitDatasetKey(selector).first}: no schema reported for version(s) ${versions.joinToString(", ")} " +
    "— the holding agents could not describe it within the descriptor limits"
)

// Resolves a "Name[:version]" selector against the schemas, failing with a filter-aware error when empty.
private data class ResolvedSchemas(val name: String, val matching: Map<String, Map<String, String>>)

private fun resolveSchemas(selector: String, snap: FleetSnapshot): ResolvedSchemas {
  val matching = matchingSchemas(selector, snap)
  if (matching.isEmpty()) {
    error("no dataset $selector among agents matching your filter")
  }
  return ResolvedSchemas(splitDatasetKey(selector).first, matching)
}

/**
 * One section per selected dataset, appended below the breakdown tables. With no selector, every
 * dataset the fleet reported is described, one section per distinct name.
 */
fun renderDescribeSections(
  selectors: List<String>,
  format: DescribeFormat,
  snap: FleetSnapshot,
  bold: (String) -> String = { it },
): List<String> {
  val targets = selectors.ifEmpty {
    (snap.schemas.keys + snap.truncatedDatasets).map { splitDatasetKey(it).first }.distinct().sorted()
  }
  // Schemas absent while datasets are present means the server did not honour the request —
  // most likely one that predates --describe. Say so rather than printing nothing.
  if (targets.isEmpty()) {
    return listOf(
      "",
      if (snap.byDataset.isEmpty()) "No datasets reported by the matching agents."
      else "Server returned no schemas; it may predate --describe support.",
    )
  }
  return targets.flatMap { selector ->
    listOf("") + when (format) {
      DescribeFormat.PLAIN -> renderDescribe(selector, snap, bold)
      DescribeFormat.KOTLIN -> renderSnippet(selector, snap, DescribeFormat.KOTLIN)
      DescribeFormat.PYTORCH -> renderSnippet(selector, snap, DescribeFormat.PYTORCH)
    }
  }
}

fun renderDescribe(
  selector: String,
  snap: FleetSnapshot,
  bold: (String) -> String = { it },
): List<String> {
  val truncated = truncatedVersions(selector, snap)
  if (truncated.isNotEmpty() && matchingSchemas(selector, snap).isEmpty()) {
    return truncatedNotice(selector, truncated)
  }
  val (name, matching) = resolveSchemas(selector, snap)

  // Row keyed by (field, type) so type drift surfaces as separate rows; Versions lists membership.
  data class FieldType(val field: String, val type: String)

  val versionsByFieldType = linkedMapOf<FieldType, MutableList<String>>()
  for ((key, fields) in matching) {
    val version = splitDatasetKey(key).second ?: ""
    for ((field, canonical) in fields) {
      versionsByFieldType.getOrPut(FieldType(field, describeType(canonical))) { mutableListOf() }.add(version)
    }
  }

  // All field rows in one group so the table renders flat (no inter-row rules).
  val rows = versionsByFieldType.entries
    .sortedWith(compareBy<Map.Entry<FieldType, MutableList<String>>> { it.key.field }.thenBy { it.key.type })
    .map { e -> listOf(e.key.field, e.key.type, e.value.sorted().joinToString(", ")) }
  // The filter line is printed once by renderFleet above this section.
  return renderTable(name, listOf("", "Type", "Versions"), listOf(rows), emptySet(), bold) +
    (if (truncated.isEmpty()) emptyList() else truncatedNotice(selector, truncated))
}

fun renderSnippet(
  selector: String,
  snap: FleetSnapshot,
  target: DescribeFormat,
): List<String> {
  // one schema-less dataset must not abort the whole --describe run, so it renders as a comment
  val truncated = truncatedVersions(selector, snap)
  if (truncated.isNotEmpty() && matchingSchemas(selector, snap).isEmpty()) {
    val lead = if (target == DescribeFormat.PYTORCH) "#" else "//"
    return listOf("$lead ${splitDatasetKey(selector).first}: no schema reported, cannot generate a declaration")
  }
  val (name, matching) = resolveSchemas(selector, snap)
  require(matching.size == 1) {
    "dataset $name has multiple versions; pin one with --dataset $name:<version>"
  }
  val fields = matching.values.single()
  return when (target) {
    DescribeFormat.PYTORCH -> snippetPytorch(name, fields)
    DescribeFormat.KOTLIN -> snippetKotlin(name, fields)
    DescribeFormat.PLAIN -> error("plain is rendered by renderDescribe")
  }
}

private val SAFE_IDENTIFIER = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

// Guards against code injection: a malicious agent field/dataset name must never reach the snippet source.
private fun requireSafeIdentifier(kind: String, value: String) {
  require(SAFE_IDENTIFIER.matches(value)) {
    "cannot --snippet: $kind name '$value' is not a valid code identifier (only letters, digits, underscore)"
  }
}

private fun snippetPytorch(name: String, fields: Map<String, String>): List<String> {
  requireSafeIdentifier("dataset", name)
  val lines = mutableListOf("class $name(ifed.Dataset):")
  for ((field, canonical) in fields) {
    requireSafeIdentifier("field", field)
    val rendered = pytorchType(field, canonical)
    // A comment placeholder is a standalone line (bfloat16 / unrecognized types have no descriptor).
    if (rendered.startsWith("#")) lines.add("    $rendered") else lines.add("    $field = $rendered")
  }
  return lines
}

private fun snippetKotlin(name: String, fields: Map<String, String>): List<String> {
  requireSafeIdentifier("dataset", name)
  val lines = mutableListOf("data class ${name}Record(")
  for ((field, canonical) in fields) {
    requireSafeIdentifier("field", field)
    val rendered = kotlinType(field, canonical)
    // An unrecognized type is a standalone comment line (never a raw type interpolated into source).
    if (rendered.startsWith("//")) lines.add("    $rendered") else lines.add("    val $field: $rendered,${kotlinLossyFlag(canonical)}")
  }
  lines.add(")")
  return lines
}

// --- generic box-drawing core ---

private fun renderTable(
  cornerTitle: String,
  headers: List<String>,
  groups: List<List<Row>>,
  rightAlign: Set<Int>,
  bold: (String) -> String,
): List<String> {
  val cols = headers.size
  // Sanitize cells up front so column widths match the rendered (sanitized) text.
  val cleanGroups = groups.map { group -> group.map { row -> row.map { sanitizeCell(it) } } }
  val rows = cleanGroups.flatten()
  val widths = (0 until cols).map { c ->
    val header = if (c == 0) cornerTitle else headers[c]
    val cells = rows.map { it[c].length }
    maxOf(header.length, cells.maxOrNull() ?: 0)
  }

  fun rule(l: Char, m: Char, r: Char): String =
    l + widths.joinToString(m.toString()) { "─".repeat(it + 2) } + r

  fun cell(c: Int, text: String, boldText: Boolean): String {
    val padded = if (c in rightAlign) text.padStart(widths[c]) else text.padEnd(widths[c])
    return if (boldText) bold(padded) else padded
  }

  fun dataRow(row: Row): String {
    val parts = row.mapIndexed { c, text ->
      // First column is the section/dimension label: bold when present.
      cell(c, text, c == 0 && text.isNotEmpty())
    }
    return "│ ${parts.joinToString(" │ ")} │"
  }

  val lines = mutableListOf<String>()
  lines.add(rule('┌', '┬', '┐'))
  val headerCells = (0 until cols).map { c ->
    val text = if (c == 0) cornerTitle else headers[c]
    bold(if (c in rightAlign) text.padStart(widths[c]) else text.padEnd(widths[c]))
  }
  lines.add("│ ${headerCells.joinToString(" │ ")} │")
  for (group in cleanGroups) {
    lines.add(rule('├', '┼', '┤'))
    for (r in group) lines.add(dataRow(r))
  }
  lines.add(rule('└', '┴', '┘'))
  return lines
}

// Strip C0/C1 controls, DEL, and line/paragraph separators so a crafted cell can't inject terminal sequences.
private fun sanitizeCell(raw: String): String = buildString(raw.length) {
  for (c in raw) {
    if (isControlChar(c.code)) append('?') else append(c)
  }
}

private fun isControlChar(code: Int): Boolean =
  code < 0x20 || code == 0x7F || (code in 0x80..0x9F) || code == 0x2028 || code == 0x2029

private fun byCountThenKey() =
  compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }

private fun appendReplicaWarning(snap: FleetSnapshot, lines: MutableList<String>) {
  if (snap.replicasReached < snap.replicasTotal) {
    lines.add("warning: reached only ${snap.replicasReached}/${snap.replicasTotal} replicas — counts may be undercounted")
  }
}

private fun filterSummary(filter: FleetFilter): String {
  val parts = buildList {
    filter.population?.let { add("population=$it") }
    filter.version?.let { add("version=$it") }
    // Fold the agent-abi version into the engine echo: engine=pytorch:2.0.0,pytorch:1.0.0
    val eng = filter.engine
    val ev = filter.engineVersion
    when {
      eng != null && ev != null -> add("engine=" + ev.joinToString(",") { "${eng.name.lowercase()}:$it" })
      eng != null -> add("engine=${eng.name.lowercase()}")
      ev != null -> add("engine=" + ev.joinToString(",") { "pytorch:$it" })
    }
    filter.runtimeVersion?.let { add("runtime-version=$it") }
    filter.gpu?.let { add("gpu=$it") }
    filter.os?.let { add("os=$it") }
    filter.arch?.let { add("arch=$it") }
    filter.datasets?.forEach { add("dataset=$it") }
  }
  return parts.joinToString(" ")
}

// --- canonical short-type -> target renderings ---

private const val MAX_TENSOR_DIM = 1_000_000_000

private data class CanonicalType(val base: String, val dims: List<Int>)

// Returns null on malformed/overflowing dims rather than throwing.
private fun parseCanonical(canonical: String): CanonicalType? {
  val open = canonical.indexOf('[')
  if (open < 0) return CanonicalType(canonical, emptyList())
  if (!canonical.endsWith("]")) return null
  val base = canonical.substring(0, open)
  val dimTokens = canonical.substring(open + 1, canonical.length - 1)
    .split(',').filter { it.isNotBlank() }
  val dims = dimTokens.map { it.trim().toIntOrNull() ?: return null }
  if (dims.any { it < 0 || it > MAX_TENSOR_DIM }) return null
  return CanonicalType(base, dims)
}

// Per-base rendering for every target; a base absent from this table is treated as unrecognized.
private data class BaseType(
  val describe: String,   // describe-table scalar text
  val pytorch: String?,   // PyTorch DSL name; null = no SDK descriptor (bfloat16)
  val bits: Int?,         // bits= arg for Integer/Float; null for bool/string
  val kotlin: String,     // Kotlin element type
  val lossy: String?,     // scalar lossy-flag suffix for the Kotlin snippet; null = lossless
)

private val BASES: Map<String, BaseType> = mapOf(
  "int8" to BaseType("Integer(8)", "Integer", 8, "Byte", null),
  "int16" to BaseType("Integer(16)", "Integer", 16, "Short", null),
  "int32" to BaseType("Integer(32)", "Integer", 32, "Int", null),
  "int64" to BaseType("Integer(64)", "Integer", 64, "Long", null),
  "uint8" to BaseType("Integer(8)", "Integer", 8, "Int", null),
  "float16" to BaseType("Float(16)", "Float", 16, "Float", " // float16"),
  "float32" to BaseType("Float(32)", "Float", 32, "Float", null),
  "float64" to BaseType("Float(64)", "Float", 64, "Double", null),
  "bfloat16" to BaseType("BFloat16", null, 16, "Float", " // bfloat16"),
  "bool" to BaseType("Bool", "Boolean", null, "Boolean", null),
  "string" to BaseType("String", "String", null, "String", null),
)

private fun describeType(canonical: String): String {
  val (base, dims) = parseCanonical(canonical) ?: return canonical
  val scalar = BASES[base]?.describe ?: base
  return if (dims.isEmpty()) scalar else "$scalar[${dims.joinToString(",")}]"
}

// Unrecognized/bfloat16 bases render a flagged comment that never echoes the untrusted type string.
private fun pytorchType(field: String, canonical: String): String {
  val (base, dims) = parseCanonical(canonical) ?: return "# $field: unrecognized type, no PyTorch SDK descriptor"
  if (base == "bfloat16") return "# $field: bfloat16 has no PyTorch SDK descriptor"
  val spec = BASES[base] ?: return "# $field: unrecognized type, no PyTorch SDK descriptor"
  val name = spec.pytorch ?: return "# $field: unrecognized type, no PyTorch SDK descriptor"
  val args = buildList {
    dims.forEach { add(it.toString()) }
    if (spec.bits != null) add("bits=${spec.bits}")
  }
  return "$name(${args.joinToString(", ")})"
}

// Returns a Kotlin type, or a "// ..." comment for unrecognized bases that never echoes the type string.
private fun kotlinType(field: String, canonical: String): String {
  val (base, dims) = parseCanonical(canonical) ?: return "// $field: unrecognized type"
  val element = BASES[base]?.kotlin ?: return "// $field: unrecognized type"
  return if (dims.isEmpty()) element else "List<$element>"
}

// Inline flag for the lossy Kotlin snippet — half-floats lose precision and tensors are flattened.
private fun kotlinLossyFlag(canonical: String): String {
  val (base, dims) = parseCanonical(canonical) ?: return ""
  return if (dims.isNotEmpty()) " // [${dims.joinToString(",")}] flattened" else BASES[base]?.lossy ?: ""
}
