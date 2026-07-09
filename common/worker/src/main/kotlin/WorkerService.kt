package org.jetbrains.ifed.common.worker

import com.uber.m3.tally.RootScopeBuilder
import com.uber.m3.tally.Scope
import io.grpc.ManagedChannel
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder
import io.ktor.server.application.*
import io.temporal.client.WorkflowClient
import io.temporal.common.reporter.MicrometerClientStatsReporter
import io.temporal.serviceclient.WorkflowServiceStubs
import io.temporal.serviceclient.WorkflowServiceStubsOptions
import io.temporal.worker.Worker
import io.temporal.worker.WorkerFactory
import io.temporal.worker.WorkerOptions
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.common.metrics.AppMetrics
import org.jetbrains.ifed.common.server.createServer
import org.slf4j.Logger
import java.io.File
import java.util.concurrent.TimeUnit

abstract class WorkerService(
  private val serviceName: String,
  port: Int,
  private val temporalEndpoint: String,
  private val taskQueue: String,
  private val tls: TlsContext,
  protected val log: Logger,
  responseWriteTimeoutSeconds: Int = 120,
) : AutoCloseable {
  abstract fun Application.httpRoutes()
  abstract fun temporalJobs(worker: Worker)
  open fun workerOptions(): WorkerOptions? = null

  // Single metrics init seam for every service (prod main() and direct test construction); idempotent, lowercase tag.
  init { AppMetrics.init(serviceName.lowercase()) }

  protected val client = createWorkflowClient(temporalEndpoint)
  private lateinit var channel: ManagedChannel
  private lateinit var metricsScope: Scope
  private val factory = WorkerFactory.newInstance(client)
  private val httpServer = createServer(
    port,
    responseWriteTimeoutSeconds = responseWriteTimeoutSeconds,
    metrics = true,
  ) {
    httpRoutes()
  }

  open fun start() {
    val opts = workerOptions()
    val worker = if (opts != null) factory.newWorker(taskQueue, opts) else factory.newWorker(taskQueue)
    temporalJobs(worker)
    factory.start()
    httpServer.start(wait = false)
    runBlocking { log.info("Http server started: port=${port()}") }
    log.info("Temporal worker connected: endpoint=$temporalEndpoint")
  }

  suspend fun port(): Int = httpServer.engine.resolvedConnectors().first().port

  fun stop() {
    channel.shutdown()
    httpServer.stop().also { log.info("Http server stopped") }
    factory.shutdown()
    factory.awaitTermination(10, TimeUnit.SECONDS).also { log.info("Temporal worker stopped") }
    // Close after factory.shutdown() so the final report tick is not dropped; releases the Tally scheduler thread.
    metricsScope.close()
    log.info("$serviceName stopped gracefully")
  }

  private fun createWorkflowClient(serverEndpoint: String): WorkflowClient {
    log.debug("Creating Workflow client for Temporal server at $serverEndpoint")
    val (host, port) = serverEndpoint.split(":")
    val channelBuilder = NettyChannelBuilder
      .forAddress(host, port.toInt())
      .keepAliveTime(30, TimeUnit.SECONDS)
      .keepAliveTimeout(10, TimeUnit.SECONDS)
      .keepAliveWithoutCalls(true)
    if (tls.isConfigured) {
      log.info("Configuring TLS connection to Temporal with certificates")
      channelBuilder.sslContext(
        GrpcSslContexts.configure(SslContextBuilder.forClient())
          .trustManager(File(tls.caPath!!))
          .keyManager(File(tls.certPath!!), File(tls.keyPath!!))
          .build()
      )
    } else if (tls.required) {
      throw IllegalStateException("TLS is required but certificates are not configured")
    } else {
      log.warn("No TLS certificates found, using plaintext connection")
      channelBuilder.usePlaintext()
    }

    channel = channelBuilder.build()
    metricsScope = RootScopeBuilder()
      .reporter(MicrometerClientStatsReporter(AppMetrics.temporalRegistry))
      .reportEvery(com.uber.m3.util.Duration.ofSeconds(10.0))
    val serviceStubsBuilder = WorkflowServiceStubsOptions.newBuilder()
      .setChannel(channel)
      .setMetricsScope(metricsScope)
    val service = WorkflowServiceStubs.newServiceStubs(serviceStubsBuilder.build())
    return WorkflowClient.newInstance(service)
  }

  override fun close() {
    try {
      stop()
    } catch (e: Exception) {
      log.error("Error while closing $serviceName", e)
    }
  }
}
