package org.jetbrains.ifed.assigner.service

import org.jetbrains.ifed.engine.api.common.ExecutionWarning

import com.fasterxml.jackson.module.kotlin.readValue
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.DeserializationFeature
import kotlinx.coroutines.CancellationException
import org.jetbrains.ifed.assigner.api.http.category
import org.jetbrains.ifed.common.serialize.jsonMapper
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.temporal.worker.Worker
import org.jetbrains.ifed.assigner.api.http.*
import org.jetbrains.ifed.assigner.api.temporal.Constants
import org.jetbrains.ifed.assigner.core.AssignerCore
import org.jetbrains.ifed.assigner.core.DependencyRegistryOverStorage
import org.jetbrains.ifed.assigner.core.DependencySourceException
import org.jetbrains.ifed.assigner.core.IterationSearch
import org.jetbrains.ifed.assigner.core.TooManyAgentsException
import org.jetbrains.ifed.common.std.csvOrNull
import org.jetbrains.ifed.common.worker.WorkerService
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.population.VersionRange
import org.slf4j.LoggerFactory
import java.io.InputStream

private val logMapper = jsonMapper()
private val dependencyLog = LoggerFactory.getLogger(AssignerService::class.java)
private val abortMapper = jsonMapper()
  .enable(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
  .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)

private const val LOG_INGEST_MAX_DECOMPRESSED_BYTES: Long = 8L * 1024 * 1024
private const val REPORT_ERROR_MAX_DECOMPRESSED_BYTES: Long = 2L * 1024 * 1024

// an agent sends at most 1 MB of dataset descriptors; the rest is margin for JSON and non-ASCII field names
private const val MAX_REQUEST_BODY_BYTES: Long = 4L * 1024 * 1024

private const val MAX_DESCRIPTORS = 64
private const val MAX_DESCRIPTOR_FIELDS = 5000
// headroom over the writer's 1024-char field-name bound so a writer bump needs no server deploy
private const val MAX_FIELD_TEXT_LEN = 2048

// Mirrors dataset:common ALLOWED_TYPE_PATTERN; keeps a code-bearing type value out of emitted source.
private val ALLOWED_TYPE_PATTERN = Regex("^[a-zA-Z][a-zA-Z0-9.\\[\\],]*$")

private fun hasControlChars(s: String): Boolean =
  s.any { it.code < 0x20 || it.code == 0x7F || it.code in 0x80..0x9F || it.code == 0x2028 || it.code == 0x2029 }

// Validates agent-reported dataset descriptors at the ingest boundary; returns a 400 reason or null.
internal fun validateDescriptors(descriptors: List<DatasetDescriptor>): String? {
  if (descriptors.size > MAX_DESCRIPTORS) return "Too many descriptors (max $MAX_DESCRIPTORS)"
  for (d in descriptors) {
    val nameOk =
      if (d.name.startsWith("__")) DatasetIdentity.SAFE_SEGMENT.matches(d.name)
      else DatasetIdentity.DATASET_NAME.matches(d.name)
    if (!nameOk) return "Invalid dataset name"
    if (!DatasetIdentity.SAFE_SEGMENT.matches(d.version)) return "Invalid dataset version"
    // browse reads `truncated` as "no schema exists for this key", so a schema alongside it must not pass
    if (d.truncated && d.fields.isNotEmpty()) return "A truncated descriptor must carry no fields"
    if (d.fields.size > MAX_DESCRIPTOR_FIELDS) return "Too many fields (max $MAX_DESCRIPTOR_FIELDS)"
    for ((k, v) in d.fields) {
      if (k.length > MAX_FIELD_TEXT_LEN || v.length > MAX_FIELD_TEXT_LEN) {
        return "Field text too long (max $MAX_FIELD_TEXT_LEN chars)"
      }
      if (hasControlChars(k) || hasControlChars(v)) return "Field text contains control characters"
      if (!ALLOWED_TYPE_PATTERN.matches(v)) return "Invalid field type"
    }
  }
  return null
}

/**
 * Wraps an [InputStream] and enforces a hard byte-count ceiling on reads.
 *
 * Guards against gzip bombs: a small compressed payload can expand by 1000x+ when
 * decompressed. Routes pass the maximum expected plaintext size and this wrapper
 * throws [BadRequestException] as soon as the underlying stream reports more bytes.
 */
private class LimitingInputStream(
  private val delegate: InputStream,
  private val max: Long,
) : InputStream() {
  private var count: Long = 0

  override fun read(): Int {
    val b = delegate.read()
    if (b == -1) return -1
    bump(1)
    return b
  }

  override fun read(b: ByteArray, off: Int, len: Int): Int {
    val n = delegate.read(b, off, len)
    if (n > 0) bump(n.toLong())
    return n
  }

  override fun close() { delegate.close() }

  private fun bump(n: Long) {
    count += n
    if (count > max) {
      throw BadRequestException("decompressed body exceeds limit")
    }
  }
}

/**
 * Read a request body that may be either gzip-compressed JSON or plain JSON into a [T].
 *
 * The helper:
 *   - Attempts gzip first (the hot path — the agent client always sends gzipped bodies).
 *   - Falls back to plain JSON on [java.util.zip.ZipException] (also the behaviour
 *     expected by existing clients that predate the gzip upgrade).
 *   - Caps decompressed and plain-JSON size at [maxBytes].
 */
private inline fun <reified T> readMaybeGzip(bytes: ByteArray, maxBytes: Long, mapper: ObjectMapper = logMapper): T =
  try {
    val gz = java.util.zip.GZIPInputStream(bytes.inputStream())
    val limited = LimitingInputStream(gz, maxBytes)
    limited.use { mapper.readValue(it) }
  } catch (_: java.util.zip.ZipException) {
    if (bytes.size > maxBytes) throw BadRequestException("Request body too large")
    mapper.readValue(bytes)
  }

fun Routing.assignerRoutes(assigner: AssignerApi) {
  route("/assigner/v2") {
    post("/task:request") {
      val request = call.receive<AgentTaskRequest>()
      val violation = validateDescriptors(request.datasets)
      if (violation != null) {
        call.respond(HttpStatusCode.BadRequest, violation)
        return@post
      }
      try {
        val response = assigner.assign(request)
        call.respond(response)
      } catch (_: TooManyAgentsException) {
        call.respond(HttpStatusCode.TooManyRequests, "Too many waiting agents")
      }
    }

    post("/task:propose") {
      val proposal = call.receive<AgentProposal>()
      val decision = assigner.propose(proposal)
      call.respond(decision)
    }

    post("/task:submit") {
      val submission = call.receive<AgentSubmission>()
      if (submission.warnings.orEmpty().size > ExecutionWarning.MAX_WARNINGS ||
          submission.warnings.orEmpty().any { !it.valid() }) {
        call.respond(HttpStatusCode.BadRequest, "Invalid warnings")
        return@post
      }
      val submitted = assigner.submit(submission)
      val code = if (submitted) HttpStatusCode.OK else HttpStatusCode.Gone
      call.respond(code)
    }
    post("/dependency:resolve") {
      val request = call.receive<DependencyResolveRequest>()
      val response = try {
        assigner.resolveDependencies(request)
      } catch (error: DependencySourceException) {
        dependencyLog.warn("Dependency source unavailable", error)
        call.respond(HttpStatusCode.ServiceUnavailable, error.message ?: "Dependency source unavailable")
        return@post
      }
      call.respond(response)
    }
    post("/log:ingest") {
      val bytes = call.receive<ByteArray>()
      val batch: AgentLogBatch = try {
        readMaybeGzip(bytes, LOG_INGEST_MAX_DECOMPRESSED_BYTES)
      } catch (e: BadRequestException) {
        call.respond(HttpStatusCode.BadRequest, e.message ?: "bad request")
        return@post
      }
      val maxFieldLen = 256
      if (batch.agentId.length > maxFieldLen || batch.taskId.length > maxFieldLen ||
        batch.population.length > maxFieldLen || (batch.iterationId?.length ?: 0) > maxFieldLen) {
        call.respond(HttpStatusCode.BadRequest, "Metadata field too long (max $maxFieldLen chars)")
        return@post
      }
      if (batch.entries.size > 100) {
        call.respond(HttpStatusCode.BadRequest, "Too many entries (max 100)")
        return@post
      }
      if (batch.entries.any { it.message.length > 10240 }) {
        call.respond(HttpStatusCode.BadRequest, "Message too large (max 10KB)")
        return@post
      }
      if (batch.entries.any { (it.loggerName?.length ?: 0) > maxFieldLen }) {
        call.respond(HttpStatusCode.BadRequest, "Logger name too long (max $maxFieldLen chars)")
        return@post
      }
      assigner.ingestLogs(batch)
      call.respond(HttpStatusCode.NoContent)
    }
    post("/task:abort") {
      val bytes = call.receive<ByteArray>()
      val batch: AgentAbortBatch = try {
        readMaybeGzip(bytes, REPORT_ERROR_MAX_DECOMPRESSED_BYTES, abortMapper)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        call.respond(HttpStatusCode.BadRequest, "Invalid failure report")
        return@post
      }
      if (batch.entries.any { it.reason == null || it.stage == null || it.context?.valid() == false ||
          it.reason?.category()?.let { category -> category != it.category } == true }) {
        call.respond(HttpStatusCode.BadRequest, "Inconsistent failure category and reason")
        return@post
      }
      val maxEntries = AgentAbort.MAX_ENTRIES_PER_BATCH
      if (batch.entries.size > maxEntries) {
        call.respond(HttpStatusCode.BadRequest, "Too many entries (max $maxEntries)")
        return@post
      }
      if (batch.entries.any {
          it.agentId.length > AgentAbort.AGENT_ID_MAX ||
            it.taskId.length > AgentAbort.TASK_ID_MAX ||
            it.iterationId.length > AgentAbort.ITERATION_ID_MAX ||
            it.population.length > AgentAbort.POPULATION_MAX
      }) {
        call.respond(HttpStatusCode.BadRequest, "Metadata field too long (max ${AgentAbort.AGENT_ID_MAX} chars)")
        return@post
      }
      // Cap distinct iterationIds per HTTP request — bounds Temporal signal amplification:
      // one POST fans out to at most MAX_DISTINCT_ITERATIONS_PER_BATCH child-workflow signals.
      val distinctIterations = batch.entries.mapTo(mutableSetOf()) { it.iterationId }
      if (distinctIterations.size > AgentAbort.MAX_DISTINCT_ITERATIONS_PER_BATCH) {
        call.respond(
          HttpStatusCode.BadRequest,
          "Too many distinct iterationIds in one batch (max ${AgentAbort.MAX_DISTINCT_ITERATIONS_PER_BATCH})"
        )
        return@post
      }
      assigner.abort(batch)
      call.respond(HttpStatusCode.NoContent)
    }
    get("/fleet:browse") {
      val params = call.request.queryParameters
      val local = params["local"]?.toBooleanStrictOrNull() ?: false
      val filter = try {
        val population = params["population"]?.also { IterationSearch.validatePopulation(it) }
        val engine = params["engine"]?.let { ExecutionEngineType.valueOf(it.uppercase()) }
        val engineVersion = params["engineVersion"]?.csvOrNull()
        params["version"]?.let { VersionRange.of(it) } // validate for throwing side-effect
        params["runtimeVersion"]?.let { VersionRange.of(it) } // validate for throwing side-effect
        val datasets = params.getAll("dataset")?.onEach { validateDatasetSelector(it) }?.takeIf { it.isNotEmpty() }
        FleetFilter(
          population = population,
          version = params["version"],
          engine = engine,
          engineVersion = engineVersion,
          runtimeVersion = params["runtimeVersion"],
          gpu = params["gpu"]?.toBooleanStrictOrNull(),
          os = params["os"],
          arch = params["arch"],
          datasets = datasets,
          describeAll = params["describeAll"]?.toBooleanStrictOrNull() ?: false,
        )
      } catch (e: IllegalArgumentException) {
        call.respond(HttpStatusCode.BadRequest, e.message ?: "bad request")
        return@get
      }
      call.respond(assigner.browse(filter, local))
    }
  }
}

class AssignerService(ctx: AssignerContext) : WorkerService(
  serviceName = "Assigner",
  port = ctx.port,
  temporalEndpoint = ctx.temporalEndpoint,
  taskQueue = Constants.ASSIGNMENT_TASK_QUEUE,
  tls = ctx.tls,
  log = LoggerFactory.getLogger(AssignerService::class.java),
  responseWriteTimeoutSeconds = ctx.responseWriteTimeoutSeconds,
  maxBodySizeBytes = MAX_REQUEST_BODY_BYTES,
) {
  private val dependencies = DependencyRegistryOverStorage(ctx.dependencies)
  private val fleetPeers = DnsFleetPeers(ctx.peersDns, ctx.port)
  private val fleetPeerClient = FleetPeerHttpClient()
  private val protocolV2 = AssignerCore(ctx.coreContext, client, dependencies, fleetPeers, fleetPeerClient)
  override fun Application.httpRoutes() {
    routing { assignerRoutes(protocolV2) }
  }

  override fun temporalJobs(worker: Worker) {
  }

  override fun start() {
    protocolV2.start()
    super.start()
  }

  override fun close() {
    try {
      protocolV2.close()
    } catch (e: Exception) {
      log.error("Error closing AssignerCore", e)
    }
    try {
      fleetPeerClient.close()
    } catch (e: Exception) {
      log.error("Error closing FleetPeerHttpClient", e)
    }
    super.close()
  }

}
