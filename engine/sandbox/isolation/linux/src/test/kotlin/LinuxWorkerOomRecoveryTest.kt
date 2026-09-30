package org.jetbrains.ifed.engine.sandbox.isolation.linux

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.testcontainers.containers.GenericContainer
import org.testcontainers.utility.DockerImageName
import org.testcontainers.utility.MountableFile
import java.io.File
import java.time.Duration
import kotlin.test.assertContains
import kotlin.test.assertEquals

@Tag("docker")
class LinuxWorkerOomRecoveryTest {
  @Test
  @Timeout(240)
  fun `kernel OOM kills only the worker and the pool recovers`() {
    GenericContainer(DockerImageName.parse("eclipse-temurin:17-jdk-noble")).use { container ->
      container.withPrivilegedMode(true)
        .withCreateContainerCmdModifier {
          it.hostConfig!!.withMemory(1536L * 1024 * 1024).withMemorySwap(1536L * 1024 * 1024)
            .withInit(true).withCgroupnsMode("private")
        }
        .withStartupTimeout(Duration.ofSeconds(30))
        .withCommand("sleep", "infinity")
        .withCopyFileToContainer(MountableFile.forHostPath(System.getProperty("ifed.oom.entrypoint")), "/entrypoint.sh")
      val classpath = System.getProperty("ifed.oom.classpath").split(File.pathSeparator)
        .map(::File).filter { it.exists() }.mapIndexed { index, file ->
          val target = "/test-classpath/$index" + if (file.isFile) ".jar" else ""
          container.withCopyFileToContainer(MountableFile.forHostPath(file.absolutePath), target)
          target
        }.joinToString(":")
      container.start()
      val result = container.execInContainer(
        "/bin/sh", "/entrypoint.sh", "timeout", "--kill-after=5", "180", "java", "-Xmx256m", "-XX:ActiveProcessorCount=2",
        "-cp", classpath, LinuxWorkerOomScenario::class.java.name,
      )
      val output = result.stdout + result.stderr
      assertEquals(0, result.exitCode, output)
      assertContains(output, "KERNEL_OOM_RECOVERY_PASSED")
      println(output)
    }
  }
}
