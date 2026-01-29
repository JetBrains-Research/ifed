package org.jetbrains.ifed.common.worker

import io.grpc.ManagedChannel
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder
import io.ktor.server.application.*
import io.temporal.client.WorkflowClient
import io.temporal.serviceclient.WorkflowServiceStubs
import io.temporal.serviceclient.WorkflowServiceStubsOptions
import io.temporal.worker.Worker
import io.temporal.worker.WorkerFactory
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.common.server.createServer
import org.slf4j.Logger
import java.io.File
import java.util.concurrent.TimeUnit

abstract class WorkerService(
  private val serviceName: String,
  port: Int,
  private val temporalEndpoint: String,
  private val taskQueue: String,
  private val tlsCertPath: String?,
  private val tlsKeyPath: String?,
  private val tlsCaPath: String?,
  protected val log: Logger,
) : AutoCloseable {
  abstract fun Application.httpRoutes()
  abstract fun temporalJobs(worker: Worker)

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
    val tlsConfigured = tlsCertPath != null && tlsKeyPath != null && tlsCaPath != null
    val requireTls = System.getenv("REQUIRE_TLS")?.toBoolean() ?: false
    if (tlsConfigured) {
      log.info("Configuring TLS connection to Temporal with certificates")
      channelBuilder.sslContext(
        GrpcSslContexts.configure(SslContextBuilder.forClient())
          .trustManager(File(tlsCaPath!!))
          .keyManager(File(tlsCertPath!!), File(tlsKeyPath!!))
          .build()
      )
    } else if (requireTls) {
      throw IllegalStateException("TLS is required but certificates are not configured")
    } else {
      log.warn("No TLS certificates found, using plaintext connection")
      channelBuilder.usePlaintext()
    }

    channel = channelBuilder.build()
    val serviceStubsBuilder = WorkflowServiceStubsOptions.newBuilder()
      .setChannel(channel)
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
