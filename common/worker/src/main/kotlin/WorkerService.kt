package org.jetbrains.ifed.common.worker

import io.grpc.ManagedChannel
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import io.ktor.server.application.*
import io.temporal.client.WorkflowClient
import io.temporal.serviceclient.WorkflowServiceStubs
import io.temporal.serviceclient.WorkflowServiceStubsOptions
import io.temporal.worker.Worker
import io.temporal.worker.WorkerFactory
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.common.server.createServer
import org.slf4j.Logger
import java.util.concurrent.TimeUnit

abstract class WorkerService(
  private val serviceName: String,
  port: Int,
  private val temporalEndpoint: String,
  private val taskQueue: String,
  protected val log: Logger,
) : AutoCloseable {
  abstract fun Application.httpRoutes()
  abstract fun temporalJobs(worker: Worker)

  private var grpcChannel: ManagedChannel? = null
  protected val client = createWorkflowClient(temporalEndpoint)
  private lateinit var channel: ManagedChannel
  private val factory = WorkerFactory.newInstance(client)
  private val httpServer = createServer(port) {
    httpRoutes()
  }

  fun start() {
    val worker = factory.newWorker(taskQueue)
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
    log.info("$serviceName service is stopped gracefully")

    // Shutdown the gRPC channel if it was created
    grpcChannel?.let {
      it.shutdown()
      it.awaitTermination(5, TimeUnit.SECONDS)
      log.info("gRPC channel shut down")
    }

    log.info("$serviceName is stopped gracefully")
  }

  private fun createWorkflowClient(serverEndpoint: String): WorkflowClient {
    log.debug("Creating Workflow client for Temporal server at $serverEndpoint")
    val (host, port) = serverEndpoint.split(":")

    // Check if TLS certificates are provided via environment variables
    val tlsCertPath = System.getenv("TEMPORAL_TLS_CERT")
    val tlsKeyPath = System.getenv("TEMPORAL_TLS_KEY")
    val tlsCaPath = System.getenv("TEMPORAL_TLS_CA")

    val serviceStubsBuilder = WorkflowServiceStubsOptions.newBuilder()

    // Configure TLS if certificates are available
    if (tlsCertPath != null && tlsKeyPath != null && tlsCaPath != null) {
      log.info("Configuring TLS connection to Temporal with certificates")

      // Use GrpcSslContexts to properly configure SSL with ALPN support
      val sslContext = io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts.configure(
        io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder.forClient()
      )
        .trustManager(java.io.File(tlsCaPath))
        .keyManager(java.io.File(tlsCertPath), java.io.File(tlsKeyPath))
        .build()

      // Create a custom channel with TLS
      // Override server name to match certificate (temporal-server) even when connecting via proxy
      grpcChannel = NettyChannelBuilder
        .forAddress(host, port.toInt())
        .sslContext(sslContext)
        .overrideAuthority("temporal-server")
        .build()

      serviceStubsBuilder.setChannel(grpcChannel)
    } else {
      log.warn("No TLS certificates found, using plaintext connection")
      // For plaintext connections, we need to use a channel
      grpcChannel = NettyChannelBuilder
        .forAddress(host, port.toInt())
        .usePlaintext()
        .build()

      serviceStubsBuilder.setChannel(grpcChannel)
    }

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
