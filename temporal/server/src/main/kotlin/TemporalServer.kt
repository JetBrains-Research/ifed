package org.jetbrains.ifed.temporal.server

import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowClientOptions
import io.temporal.serviceclient.WorkflowServiceStubs
import io.temporal.serviceclient.WorkflowServiceStubsOptions
import org.jetbrains.ifed.common.std.readEnvFile
import org.jetbrains.ifed.temporal.database.createTemporalDatabase
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.ImageFromDockerfile
import org.testcontainers.lifecycle.Startable
import java.nio.file.Path
import java.time.Duration

class TemporalServer(rootDir: Path) : Startable {
    companion object {
        val log: Logger = LoggerFactory.getLogger(TemporalServer::class.java)
    }

    val network: Network = Network.newNetwork()
    val endpoint by lazy { "${container.host}:${container.firstMappedPort}" }
    val database = createTemporalDatabase(rootDir, network)

    private val serviceStubs: WorkflowServiceStubs by lazy {
        val options = WorkflowServiceStubsOptions.newBuilder()
            .setTarget(endpoint)
            .build()
        WorkflowServiceStubs.newServiceStubs(options)
    }

    val client: WorkflowClient by lazy {
        val options = WorkflowClientOptions.newBuilder().build()
        WorkflowClient.newInstance(serviceStubs, options)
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

    private val container = GenericContainer(image)
        .waitingFor(
            Wait.forLogMessage(".*Ready to serve!.*", 1)
            /*Wait.forHttp("/api/v1/namespaces/default")
                .forPort(8001)
                .forStatusCode(200)
                .withStartupTimeout(Duration.ofMinutes(3))*/
        )
        .withStartupTimeout(Duration.ofMinutes(3))
        .withEnv(readEnvFile(rootDir.resolve("temporal/server/config.dev.env")))
        .dependsOn(database)
        .withExposedPorts(8000, 8001)
        .withNetwork(network)
        .withNetworkAliases("temporal-server")
        .withLogConsumer {
            val line = it.utf8String.trimEnd()
            if (line.isNotEmpty()) {
                log.info("[DOCKER] $line")
            }
        }
}