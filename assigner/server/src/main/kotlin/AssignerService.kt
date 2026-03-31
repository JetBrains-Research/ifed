package org.jetbrains.ifed.assigner.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.temporal.worker.Worker
import org.jetbrains.ifed.assigner.api.http.*
import org.jetbrains.ifed.assigner.api.temporal.Constants
import org.jetbrains.ifed.assigner.core.AssignerCore
import org.jetbrains.ifed.assigner.core.DependencyRegistryOverStorage
import org.jetbrains.ifed.assigner.core.TooManyAgentsException
import org.jetbrains.ifed.common.worker.WorkerService
import org.slf4j.LoggerFactory

private val logMapper = ObjectMapper().registerKotlinModule()

fun Routing.assignerRoutes(assigner: AssignerApi) {
  route("/assigner/v2") {
    post("/task:request") {
      val request = call.receive<AgentTaskRequest>()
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
      val submitted = assigner.submit(submission)
      val code = if (submitted) HttpStatusCode.OK else HttpStatusCode.Gone
      call.respond(code)
    }
    post("/dependency:resolve") {
      val request = call.receive<DependencyResolveRequest>()
      val response = assigner.resolveDependencies(request)
      call.respond(response)
    }
    post("/log:ingest") {
      val batch = if (call.request.header(HttpHeaders.ContentEncoding) == "gzip") {
        val bytes = call.receive<ByteArray>()
        val decompressed = java.util.zip.GZIPInputStream(bytes.inputStream()).readBytes()
        logMapper.readValue<AgentLogBatch>(decompressed)
      } else {
        call.receive<AgentLogBatch>()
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
) {
  private val dependencies = DependencyRegistryOverStorage(ctx.dependencies)
  private val protocolV2 = AssignerCore(ctx.coreContext, client, dependencies)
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
    super.close()
  }

}
