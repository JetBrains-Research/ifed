package buildsrc.convention

import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters

/**
 * Shared build service that limits the number of Docker-heavy test tasks
 * running in parallel. Register with maxParallelUsages=1 so integration
 * tests that start Testcontainers (Temporal, GCS emulator, etc.) don't
 * overwhelm the system with concurrent Docker containers.
 */
abstract class DockerTestLimitService : BuildService<BuildServiceParameters.None>
