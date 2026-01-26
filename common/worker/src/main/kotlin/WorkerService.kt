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
import java.io.FileWriter
import java.util.concurrent.TimeUnit

// #region agent log
private fun debugLog(location: String, message: String, data: Map<String, Any?> = emptyMap(), hypothesisId: String = "") {
  try { FileWriter("/Users/yuraaka/work/ifed/.cursor/debug.log", true).use { it.write("""{"location":"$location","message":"$message","data":$data,"hypothesisId":"$hypothesisId","timestamp":${System.currentTimeMillis()}}""" + "\n") } } catch (_: Exception) {}
}
// #endregion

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
    // #region agent log
    debugLog("WorkerService.kt:stop:entry", "stop() called", mapOf("serviceName" to "\"$serviceName\"", "channelInitialized" to this::channel.isInitialized), "A,B")
    // #endregion
    channel.shutdown()
    // #region agent log
    debugLog("WorkerService.kt:stop:after-channel", "channel.shutdown() completed", emptyMap(), "A")
    // #endregion
    httpServer.stop().also { log.info("Http server stopped") }
    // #region agent log
    debugLog("WorkerService.kt:stop:before-factory", "about to call factory.shutdown()", emptyMap(), "A")
    // #endregion
    factory.shutdown()
    // #region agent log
    debugLog("WorkerService.kt:stop:after-factory-shutdown", "factory.shutdown() completed", emptyMap(), "A")
    // #endregion
    factory.awaitTermination(10, TimeUnit.SECONDS).also { log.info("Temporal worker stopped") }
    // #region agent log
    debugLog("WorkerService.kt:stop:exit", "stop() completed successfully", emptyMap(), "A")
    // #endregion
    log.info("$serviceName service is stopped gracefully")
    log.info("$serviceName is stopped gracefully")
  }

  private fun createWorkflowClient(serverEndpoint: String): WorkflowClient {
    log.debug("Creating Workflow client for Temporal server at $serverEndpoint")
    val (host, port) = serverEndpoint.split(":")
    val channelBuilder = NettyChannelBuilder
      .forAddress(host, port.toInt())
      .keepAliveTime(30, TimeUnit.SECONDS)
      .keepAliveTimeout(10, TimeUnit.SECONDS)
      .keepAliveWithoutCalls(true)
    if (tlsCertPath != null && tlsKeyPath != null && tlsCaPath != null) {
      log.info("Configuring TLS connection to Temporal with certificates")
      channelBuilder.sslContext(
        GrpcSslContexts.configure(SslContextBuilder.forClient())
          .trustManager(File(tlsCaPath))
          .keyManager(File(tlsCertPath), File(tlsKeyPath))
          .build()
      )
    } else {
      log.warn("No TLS certificates found, using plaintext connection")
      channelBuilder.usePlaintext()
    }

    val serviceStubsBuilder = WorkflowServiceStubsOptions.newBuilder()
    // #region agent log
    channel = channelBuilder.build()
    debugLog("WorkerService.kt:createWorkflowClient", "channel built and assigned", mapOf("channelClass" to "\"${channel::class.simpleName}\""), "B")
    serviceStubsBuilder.setChannel(channel)
    // #endregion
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
