package org.jetbrains.ifed.assigner.service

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

fun Routing.assignerRoutes(assigner: AssignerApi) {
  route("/v2/assigner") {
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
