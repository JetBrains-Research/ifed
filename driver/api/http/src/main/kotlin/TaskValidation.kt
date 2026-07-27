package org.jetbrains.ifed.driver.api.http

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.population.VersionRange

private const val MAX_SLICE = 10_000_000

// Int.MAX_VALUE headroom — beyond any real iteration count, keeps the agent's index math clear of Long overflow
private const val MAX_SEPARATION_INDEX = 2_147_483_647L
private const val MAX_GROUP_KEY_LEN = 128
private val GROUP_KEY_PATTERN = Regex("^[A-Za-z0-9._:-]+$")

// Upper bounds: an unbounded count or cardinality parks a workflow forever, holding Temporal capacity.
private const val MAX_ITERATION_COUNT = 100_000L
private const val MAX_CARDINALITY = 100_000

// Maps to HTTP 400 at the route and to a clean CLI error locally.
class InvalidTaskSpecException(message: String) : IllegalArgumentException(message)

// Authoritative task-spec rules; enforced in DriverCore.createTask so no entry point can skip them.
fun validateFederatedTask(task: FederatedTask, principal: String): String? {
  gt("iterationCount", task.iterationCount, 0L)?.let { return it }
  le("iterationCount", task.iterationCount, MAX_ITERATION_COUNT)?.let { return it }
  ne("population.name", task.population.name, "")?.let { return it }
  gt("population.cardinality.min", task.population.cardinality, 0)?.let { return it }
  le("population.cardinality", task.population.cardinality, MAX_CARDINALITY)?.let { return it }
  validateArtifacts(task.computation, principal)?.let { return it }
  for (policy in task.computation.policy.dataAvailability) {
    ge("policy.dataAvailability[${policy.dataset}].minCount", policy.minCount, 0)?.let { return it }
    val slice = policy.slice ?: continue
    val field = "policy.dataAvailability[${policy.dataset}].slice"
    gt(field, slice, 0)?.let { return it }
    ge("$field (vs minCount=${policy.minCount})", slice, policy.minCount)?.let { return it }
    le("$field (max $MAX_SLICE)", slice, MAX_SLICE)?.let { return it }
  }
  task.computation.policy.require.runtimeVersion?.let { spec ->
    try {
      VersionRange.of(spec)
    } catch (e: IllegalArgumentException) {
      return "policy.require.runtime-version: ${e.message}"
    }
  }
  task.computation.policy.assignSeparation.apply {
    ge("policy.assignSeparation.iterationDelta", iterationDelta, 0L)?.let { return it }
    le("policy.assignSeparation.iterationDelta", iterationDelta, MAX_SEPARATION_INDEX)?.let { return it }
    ge("policy.assignSeparation.separationBaseIndex", separationBaseIndex, 0L)?.let { return it }
    le("policy.assignSeparation.separationBaseIndex", separationBaseIndex, MAX_SEPARATION_INDEX)?.let { return it }
    separationGroupKey?.let { key ->
      le("policy.assignSeparation.separationGroupKey.length", key.length, MAX_GROUP_KEY_LEN)?.let { return it }
      if (!GROUP_KEY_PATTERN.matches(key)) {
        return fail("policy.assignSeparation.separationGroupKey", "must match ${GROUP_KEY_PATTERN.pattern}")
      }
    }
  }
  return null
}

private fun validateArtifacts(computation: Computation, principal: String): String? {
  val prefix = uploadPrefix(principal)
  ownedArtifact("computation.serverPlan", computation.serverPlan, prefix)?.let { return it }
  ownedArtifact("computation.agentPlan", computation.agentPlan, prefix)?.let { return it }
  computation.sourceState?.let { ownedArtifact("computation.sourceState", it, prefix)?.let { e -> return e } }
  return null
}

// A client-supplied ref may only address the caller's own upload namespace, and must carry a checksum to verify.
private fun ownedArtifact(field: String, ref: ArtifactReference, prefix: String): String? {
  if (ref.checksum.isBlank()) return fail("$field.checksum", "must not be empty")
  if (ref.path.contains("..")) return fail("$field.path", "must not contain '..'")
  if (!ref.path.startsWith(prefix)) return fail("$field.path", "must start with '$prefix'")
  return null
}

// Wording mirrors common:server's route validators so remote and simulation report identically.
private fun fail(field: String, message: String): String = "Request field '$field', validation failed: $message"

private fun <T : Comparable<T>> gt(field: String, lhs: T, rhs: T): String? =
  if (lhs > rhs) null else fail(field, "$lhs > $rhs")

private fun <T : Comparable<T>> ge(field: String, lhs: T, rhs: T): String? =
  if (lhs >= rhs) null else fail(field, "$lhs >= $rhs")

private fun <T : Comparable<T>> le(field: String, lhs: T, rhs: T): String? =
  if (lhs <= rhs) null else fail(field, "$lhs <= $rhs")

private fun <T> ne(field: String, lhs: T, rhs: T): String? =
  if (lhs != rhs) null else fail(field, "'$lhs' != '$rhs'")
