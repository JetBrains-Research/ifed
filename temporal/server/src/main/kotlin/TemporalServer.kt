package org.jetbrains.ifed.temporal.server

import io.grpc.ManagedChannel
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder
import io.temporal.client.WorkflowClient
import io.temporal.serviceclient.WorkflowServiceStubs
import io.temporal.serviceclient.WorkflowServiceStubsOptions
import org.jetbrains.ifed.common.std.readEnvFile
import org.jetbrains.ifed.temporal.database.createTemporalDatabase
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.testcontainers.containers.BindMode
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.ImageFromDockerfile
import org.testcontainers.lifecycle.Startable
import java.io.File
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit

class TemporalServer(private val rootDir: Path) : Startable {
  companion object {
    val log: Logger = LoggerFactory.getLogger(TemporalServer::class.java)
    private val imageLock = Any()
  }

  val network: Network = Network.newNetwork()
  val endpoint by lazy { "${container.host}:${container.firstMappedPort}" }
  val database by lazy {
    synchronized(imageLock) {
      createTemporalDatabase(rootDir, network)
    }
  }

  private val certsDir by lazy { rootDir.resolve("temporal/certs").toAbsolutePath().toString() }

  private lateinit var channel: ManagedChannel

  private val serviceStubs: WorkflowServiceStubs by lazy {
    val (host, port) = endpoint.split(":")
    val channelBuilder = NettyChannelBuilder
      .forAddress(host, port.toInt())
      .keepAliveTime(30, TimeUnit.SECONDS)
      .keepAliveTimeout(10, TimeUnit.SECONDS)
      .keepAliveWithoutCalls(true)
    channelBuilder.sslContext(
      GrpcSslContexts.configure(SslContextBuilder.forClient())
        .trustManager(File("$certsDir/ca.cert"))
        .keyManager(File("$certsDir/client.pem"), File("$certsDir/client.key"))
        .build()
    )
    channel = channelBuilder.build()
    WorkflowServiceStubs.newServiceStubs(
      WorkflowServiceStubsOptions.newBuilder()
        .setChannel(channel)
        .build()
    )
  }

  val client: WorkflowClient by lazy {
    WorkflowClient.newInstance(serviceStubs)
  }

  override fun start() {
    log.debug("Starting container for Temporal server")
    container.start()
    log.debug("Container for Temporal server started")
  }

  override fun stop() {
    val name = container.containerName
    try {
      log.debug("Stopping container for {}", name)
      if (::channel.isInitialized) {
        channel.shutdown()
      }
      container.stop()
      database.close()
      network.close()
      log.debug("Container stopped for {}", name)
    } catch (t: Throwable) {
      log.error("Error stopping container for $name: $t")
    }
  }

  private val image = ImageFromDockerfile("ifed-temporal-server:local", false)
    .withDockerfile(rootDir.resolve("temporal/server/Dockerfile"))

  private val container by lazy {
    synchronized(imageLock) {
      GenericContainer(image)
        .waitingFor(Wait.forLogMessage(".*Ready to serve!.*", 1))
        .withStartupTimeout(Duration.ofMinutes(3))
        .withEnv(readEnvFile(rootDir.resolve("temporal/server/config.docker.env")))
        .dependsOn(database)
        .withExposedPorts(8000, 8001)
        .withNetwork(network)
        .withNetworkAliases("temporal-server")
        .withFileSystemBind(certsDir, "/etc/temporal/certs", BindMode.READ_ONLY)
        .withLogConsumer {
          val line = it.utf8String.trimEnd()
          if (line.isNotEmpty()) {
            log.info("[DOCKER] $line")
          }
        }
    }
  }
}
