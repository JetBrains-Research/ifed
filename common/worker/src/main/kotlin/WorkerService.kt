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
import io.temporal.worker.WorkerFactoryOptions
import io.temporal.worker.WorkerOptions
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.common.telemetry.AppTelemetry
import org.jetbrains.ifed.common.server.DEFAULT_MAX_BODY_SIZE_BYTES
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
  maxBodySizeBytes: Long = DEFAULT_MAX_BODY_SIZE_BYTES,
) : AutoCloseable {
  abstract fun Application.httpRoutes()
  abstract fun temporalJobs(worker: Worker)
  open fun workerOptions(): WorkerOptions? = null
  protected open val workerShutdownTimeoutSeconds: Long = 20

  private val appTelemetry = AppTelemetry(serviceName.lowercase())
  protected val client = createWorkflowClient(temporalEndpoint)
  private lateinit var channel: ManagedChannel
  private lateinit var telemetryScope: Scope
  private val activities = ActivityDrain()
  private val factory = WorkerFactory.newInstance(
    client,
    WorkerFactoryOptions.newBuilder().setWorkerInterceptors(activities).build(),
  )
  private val httpServer = createServer(
    port,
    responseWriteTimeoutSeconds = responseWriteTimeoutSeconds,
    maxBodySizeBytes = maxBodySizeBytes,
    telemetry = appTelemetry,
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
    try {
      factory.suspendPolling()
      httpServer.stop().also { log.info("Http server stopped") }
      if (!activities.drain(workerShutdownTimeoutSeconds)) {
        log.warn("Activity drain exceeded {} seconds; handing remaining work back to Temporal", workerShutdownTimeoutSeconds)
      }
      factory.shutdown()
      factory.awaitTermination(5, TimeUnit.SECONDS)
      if (!factory.isTerminated) {
        log.warn("Temporal worker termination exceeded five seconds; interrupting remaining activities")
        factory.shutdownNow()
        factory.awaitTermination(5, TimeUnit.SECONDS)
      }
      log.info("Temporal worker stopped: terminated={}", factory.isTerminated)
    } finally {
      channel.shutdown()
      telemetryScope.close()
    }
    log.info("$serviceName stopped")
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
    telemetryScope = RootScopeBuilder()
      .reporter(MicrometerClientStatsReporter(appTelemetry.temporalRegistry))
      .reportEvery(com.uber.m3.util.Duration.ofSeconds(10.0))
    val serviceStubsBuilder = WorkflowServiceStubsOptions.newBuilder()
      .setChannel(channel)
      .setMetricsScope(telemetryScope)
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
