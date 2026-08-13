package org.jetbrains.ifed.dataset.common

// the assigner rejects a descriptor over 512 fields, which starves the agent of tasks for good
private const val MAX_RECORD_FIELDS = 256

private const val MAX_FIELD_NAME = 1024

internal fun normalizeRecord(fields: Map<String, Any?>, omissions: OmissionLog): Map<String, Any> {
  val record = LinkedHashMap<String, Any>()
  // sorted order keeps the version and the .meta field order free of the producer's map order
  for (key in sortedNames(fields, omissions)) {
    if (record.size >= MAX_RECORD_FIELDS) {
      omissions.warnFieldOverflow(MAX_RECORD_FIELDS)
      break
    }
    if (!isValidFieldName(key)) {
      omissions.warnRejectedName(key)
      continue
    }
    val raw = fields[key]
    if (raw == null) {
      omissions.warnNullValue(key)
      continue
    }
    val normalized = normalize(raw)
    if (normalized == null) {
      omissions.warnUnsupportedType(key, raw)
      continue
    }
    record[key] = normalized
  }
  return record
}

// never warns: a miss falls back to normalizeRecord, which re-walks the record and logs the cause
internal fun normalizeKnownShape(
  keys: Array<String>,
  types: Array<String>,
  fields: Map<String, Any?>,
): Map<String, Any>? {
  // equal sizes plus every one of the shape's distinct keys present means the key sets are equal
  if (fields.size != keys.size) return null
  val record = LinkedHashMap<String, Any>(keys.size)
  for (i in keys.indices) {
    val raw = fields[keys[i]] ?: return null
    val normalized = normalize(raw) ?: return null
    if (typeName(normalized) != types[i]) return null
    record[keys[i]] = normalized
  }
  // a case-insensitive map resolves fields[key] to a differently-cased entry, which the slow path would store
  for (key in fields.keys) if (key !in record) return null
  return record
}

// same predicate as normalizeKnownShape, minus its alias guard: this only ever sees an already-normalized record
internal fun matchesShape(keys: Array<String>, types: Array<String>, record: Map<String, Any>): Boolean {
  if (record.size != keys.size) return false
  for (i in keys.indices) {
    val value = record[keys[i]] ?: return false
    if (typeName(value) != types[i]) return false
  }
  return true
}

internal fun schemaOf(record: Map<String, Any>): Map<String, String> {
  val schema = LinkedHashMap<String, String>(record.size)
  for ((key, value) in record) schema[key] = typeName(value)
  return schema
}

// star-projected: a Java embedder can hand over a null or non-String key through platform types
private fun sortedNames(fields: Map<*, *>, omissions: OmissionLog): List<String> {
  val names = ArrayList<String>(fields.size)
  for (key in fields.keys) {
    val field = key as? String
    if (field == null) {
      omissions.warnNullName()
      continue
    }
    names.add(field)
  }
  names.sort()
  return names
}

// same rule as FIELD_NAME_PATTERN, without allocating a Matcher per field
internal fun isValidFieldName(name: String): Boolean {
  if (name.isEmpty() || name.length > MAX_FIELD_NAME) return false
  val first = name[0]
  if (first !in 'a'..'z' && first !in 'A'..'Z' && first != '_') return false
  for (i in 1 until name.length) {
    val c = name[i]
    if (c !in 'a'..'z' && c !in 'A'..'Z' && c !in '0'..'9' && c != '_') return false
  }
  return true
}

// widening keeps .meta and the stored value consistent; a lossy conversion would corrupt more quietly
private fun normalize(value: Any): Any? = when (value) {
  is Long -> value
  is Int -> value.toLong()
  is Short -> value.toLong()
  is Byte -> value.toLong()
  is Double -> value
  is Float -> value.toDouble()
  is Boolean -> value
  is String -> value
  is Char -> value.toString()
  is Enum<*> -> value.name
  is CharSequence -> value.toString()
  else -> null
}

private fun typeName(normalized: Any): String = when (normalized) {
  is Long -> "kotlin.Long"
  is Double -> "kotlin.Double"
  is Boolean -> "kotlin.Boolean"
  is String -> "kotlin.String"
  else -> error("Normalized a value to unmapped type ${normalized::class.java.name}")
}
