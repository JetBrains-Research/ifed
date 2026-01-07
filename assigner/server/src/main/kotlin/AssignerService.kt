package org.jetbrains.ifed.assigner.service

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.temporal.worker.Worker
import org.jetbrains.ifed.assigner.api.http.AgentProposal
import org.jetbrains.ifed.assigner.api.http.AgentSubmission
import org.jetbrains.ifed.assigner.api.http.AgentTaskRequest
import org.jetbrains.ifed.assigner.api.temporal.Constants
import org.jetbrains.ifed.assigner.core.AgentSessionWorkflowImpl
import org.jetbrains.ifed.assigner.core.AssignerCore
import org.jetbrains.ifed.common.worker.WorkerService
import org.slf4j.LoggerFactory

class AssignerService(ctx: AssignerContext) : WorkerService(
  serviceName = "Assigner",
  port = ctx.port,
  temporalEndpoint = ctx.temporalEndpoint,
  taskQueue = Constants.ASSIGNMENT_TASK_QUEUE,
  tlsCertPath = ctx.tlsCertPath,
  tlsKeyPath = ctx.tlsKeyPath,
  tlsCaPath = ctx.tlsCaPath,
  log = LoggerFactory.getLogger(AssignerService::class.java)
) {
  private val protocolV2 = AssignerCore(ctx.coreContext, client)

  override fun Application.httpRoutes() {
    routing {
      route("/v2/assigner") {
        post("/task:request") {
          val request = call.receive<AgentTaskRequest>()
          val response = protocolV2.assign(request)
          call.respond(response)
        }

        post("/task:propose") {
          val proposal = call.receive<AgentProposal>()
          val decision = protocolV2.propose(proposal)
          call.respond(decision)
        }

        post("/task:submit") {
          val submission = call.receive<AgentSubmission>()
          val submitted = protocolV2.submit(submission)
          val code = if (submitted) HttpStatusCode.OK else HttpStatusCode.Gone
          call.respond(code)
        }
      }
    }
  }

  override fun temporalJobs(worker: Worker) {
    worker.registerWorkflowImplementationTypes(AgentSessionWorkflowImpl::class.java)
  }
}
