package org.jetbrains.ifed.agent.hive

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.agent.core.AgentRuntime
import org.jetbrains.ifed.agent.core.AgentRuntimeContext
import org.jetbrains.ifed.agent.core.AppDatasetDir
import org.jetbrains.ifed.common.std.requireEnv
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration.Companion.seconds

/**
 * Expected population directory structure:
 * POPULATION_BASE_DIR/
 * ├── root-population-1/
 * │   └── sub-population-1/
 * │       └── .../
 * │           └── [agents]/
 * │               ├── agent-1/
 * │               │   ├── [version]
 * │               │   └── [apps]/
 * │               │       ├── app-1/
 * │               │       │   ├── dataset-1/
 * │               │       │   └── dataset-2/
 * │               │       └── app-2/
 * │               ├── agent-2/
 * │               └── agent-3/
 * └── root-population-2/
 */

@OptIn(ExperimentalCli::class)
class Start : Subcommand("start", "Start agents") {
    val log: Logger = LoggerFactory.getLogger(Start::class.java)
    val agentPath by argument(ArgType.String, fullName = "agent-path")

    @OptIn(ExperimentalAtomicApi::class)
    override fun execute() {
        val populationBaseDir: Path = Path.of(requireEnv("POPULATION_BASE_DIR"))
        val agents = populationsFrom(populationBaseDir).map {
            val populationName = "/" + populationBaseDir.relativize(it).parent.toString()
            Pair(populationName, it)
        }.flatMap { (populationName, populationDir) ->
            Files.newDirectoryStream(populationDir).use { agentDirs ->
                agentDirs
                    .filter { Files.isDirectory(it) }
                    .map { Pair(populationName, it) }
            }
        }.map { (populationName, agentDir) ->
            val baseDir = agentDir.resolve("base").also { Files.createDirectories(it) }
            val cacheDir = agentDir.resolve("cache").also { Files.createDirectories(it) }
            val appDir = agentDir.resolve("apps").also { require(Files.exists(it) && Files.isDirectory(it)) }
            val version = agentDir.resolve("version").toFile().readText().trim().also { require(it.isNotEmpty()) }
            val ctx = AgentRuntimeContext(
                agentExe = Path.of(agentPath),
                appDatasetDirs = createAppDatasets(appDir),
                serverEndpoint = requireEnv("SERVER_ENDPOINT"),
                serverSslCertificate = System.getenv("SERVER_SSL_CERT") ?: "",
                serverApiKey = System.getenv("SERVER_API_KEY") ?: "",
                population = populationName,
                buildNumber = version,
                checksum = "",
                rounds = null,
                roundSleep = 5.seconds,
                checksumValidation = false,
                baseDir = baseDir,
                cacheDir = cacheDir,
                forceTimeout = true,
                logLevel = 0,
            )

            log.debug("Agent context: {}", ctx)
            AgentRuntime(ctx)
        }

        Runtime.getRuntime().addShutdownHook(Thread {
            log.info("Shutting down agent hive")
            runBlocking {
                agents.map {
                    launch { it.stop().withOutput(log) }
                }.toList().joinAll()
            }
        })

        runBlocking {
            log.info("Agent hive contains ${agents.size} agents")
            agents.map { agent ->
                launch {
                    agent.start()
                    var status = agent.status().withOutput(log)
                    while (status.alive) {
                        delay(1.seconds)
                        status = agent.status().withOutput(log)
                    }
                }
            }.toList().joinAll()
        }
    }

    private fun populationsFrom(baseDir: Path): List<Path> {
        if (!Files.exists(baseDir) || !Files.isDirectory(baseDir)) {
            return emptyList()
        }

        if (baseDir.fileName.toString() == "agents") {
            return listOf(baseDir)
        }

        return Files.newDirectoryStream(baseDir).use { children ->
            children.asSequence()
                .filter { Files.isDirectory(it) }
                .flatMap { populationsFrom(it) }
                .toList()
        }
    }

    private fun createAppDatasets(appDir: Path): List<AppDatasetDir> {
        val appDatasets = mutableListOf<AppDatasetDir>()
        Files.newDirectoryStream(appDir).use { appDirs ->
            appDirs.forEach { appDir -> appDatasets.add(AppDatasetDir(appDir.fileName.toString(), appDir)) }
        }

        return appDatasets
    }
}