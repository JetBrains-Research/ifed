package org.jetbrains.ifed.aggregator.service

import com.google.cloud.NoCredentials
import com.google.cloud.storage.Storage
import com.google.cloud.storage.StorageOptions
import org.testcontainers.containers.GenericContainer
import org.testcontainers.utility.DockerImageName

class StorageEmulator(
    private val port: Int,
    private val projectId: String,
) : GenericContainer<StorageEmulator>(
    DockerImageName.parse("fsouza/fake-gcs-server:1.52.3")
) {
    init {
        withExposedPorts(port)
        withCreateContainerCmdModifier { cmd ->
            cmd.withEntrypoint(
                "/bin/fake-gcs-server",
                "-scheme", "http",
                "-port", port.toString(),
                "-external-url", "http://localhost:$port"
            )
        }
    }

    val client: Storage by lazy {
        val endpoint = "http://$host:${getMappedPort(port)}"
        StorageOptions.newBuilder()
            .setHost(endpoint)
            .setProjectId(projectId)
            .setCredentials(NoCredentials.getInstance())
            .build()
            .service
    }
}