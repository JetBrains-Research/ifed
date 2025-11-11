package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.Reader
import java.io.StringWriter
import java.nio.file.Path
import java.security.MessageDigest
import java.util.*
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.time.Duration

data class AgentStatus(
    val pid: Long,
    val output: String,
    val exitCode: Int?,
    val alive: Boolean = exitCode == null
) {
    fun withOutput(log: Logger): AgentStatus {
        output.split("\n")
            .filter { it.isNotBlank() }
            .forEach { log.debug("[Agent $pid]: {}", it) }
        return this
    }
}

data class AppDatasetDir(
    val appName: String,
    val datasetsDir: Path,
)

data class AgentRuntimeContext(
    val agentExe: Path,
    val appDatasetDirs: List<AppDatasetDir>,
    val serverEndpoint: String,
    val serverSslCertificate: String,
    val population: String,
    val buildNumber: String,
    val checksum: String,
    val baseDir: Path,
    val cacheDir: Path,
    val serverApiKey: String,
    val rounds: UInt? = null,
    val roundSleep: Duration = Duration.ZERO,
    val resolveHost: String? = null,
    val forceTimeout: Boolean = false,
    val logLevel: Int = 0,
    val checksumValidation: Boolean = true,
)

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

class AgentRuntime(private val ctx: AgentRuntimeContext) : AutoCloseable {
    companion object {
        val log: Logger = LoggerFactory.getLogger(AgentRuntime::class.java)
    }

    private lateinit var process: Process

    /**
     * Starts the agent process in a non-blocking manner using a coroutine context specifically for I/O operations.
     *
     * Constructs a list of command-line arguments for the agent process based on the instance's properties such as
     * server, population, and rounds.
     * If rounds are not specified, it defaults to -1, indicating an infinite number of rounds.
     *
     * Appends the app-specific dataset directories to the command-line arguments.
     *
     * Initializes the process using `ProcessBuilder` and ensures that stderr is redirected to stdout to prevent deadlock situations.
     *
     * @throws java.io.IOException If an I/O error occurs during the process start.
     */
    suspend fun start(): Unit = withContext(Dispatchers.IO) {
        val appDirs = ctx.appDatasetDirs
            .filter { it.datasetsDir.exists() }
            .joinToString(",") { dirs -> "${dirs.appName}:${dirs.datasetsDir}" }

        val session = UUID.randomUUID().toString()
        if (!validateAgentChecksum()) {
            throw Exception("Failed to start agent process: invalid agent checksum")
        }

        /**
         * Num_rounds MUST be a finite number, otherwise it's possible resource leakage: if the parent process (IDE) had been killed
         * and the child agent process became either orphaned or adopted by an init-process.
         * In either case, we cannot automatically kill the
         * process with an infinite loop inside.
         */
        val rounds: Int = if (ctx.rounds != null) ctx.rounds.toInt() else -1
        val args = mutableListOf<String>(
            ctx.agentExe.toFile().canonicalPath,
            "--population=${ctx.population}",
            "--server=${ctx.serverEndpoint}",
            "--sleep_after_round_secs=${ctx.roundSleep.inWholeSeconds}",
            "--app_dataset_dirs=$appDirs",
            "--client_version=${ctx.buildNumber}",
            "--num_rounds=$rounds",
            "--test_cert=${ctx.serverSslCertificate}",
            "--session=$session",
            "--force_default_timeout=${ctx.forceTimeout}",
            "--cache_dir=${ctx.cacheDir}",
            "--base_dir=${ctx.baseDir}",
            "--stderrthreshold=${ctx.logLevel}"
        )

        if (ctx.resolveHost != null) {
            args.add("--resolve_host=${ctx.resolveHost}")
        }

        log.debug("Starting agent process with args: {}", args)
        /**
         * The redirectErrorStream option MUST be set, otherwise the deadlock is possible:
         * 1. Child cannot finish stream write because stdout __OR__ stderr buffer is full, so it waits for the parent to read
         * 2. Parent reads a "not-right" stream and waits until any data appears (but it cannot due to p. 1.)
         * As far as the parent has only one stream to read, there cannot be a "not-right" stream, because it's only one
         **/
        process = ProcessBuilder(args)
            .also { it.environment()["FED_AGENT_API_KEY"] = ctx.serverApiKey }
            .redirectOutput(ProcessBuilder.Redirect.PIPE)
            .redirectErrorStream(true)
            .start()

        log.debug("Agent process started with pid ${process.pid()}")
    }

    /**
     * Retrieves the current status of the agent process.
     *
     * Executes within an I/O coroutine context to read the output from the process,
     * checks if the process has exited within a 1-second timeout, and captures the
     * exit code if applicable.
     *
     * @return An `AgentStatus` object containing the process ID, output generated by the process,
     *         and the exit code (or null if the process is still running).
     */
    suspend fun status(): AgentStatus = withContext(Dispatchers.IO) {
        val output = process.inputReader().readAvailable()
        val exited = process.waitFor(1, TimeUnit.SECONDS)
        val exitCode = if (exited) process.waitFor() else null
        return@withContext AgentStatus(process.pid(), output, exitCode)
    }

    suspend fun validateAgentChecksum(): Boolean = withContext(Dispatchers.IO) {
        if (!ctx.checksumValidation) {
            log.warn("Agent checksum validation skipped due to the given option")
            return@withContext true
        }

        val expected = ctx.checksum
        val content = ctx.agentExe.toFile().readBytes()
        val hash = MessageDigest.getInstance("SHA-512").digest(content)
        val actual = hash.toHex()
        return@withContext actual == expected
    }

    /**
     * Stops the currently running agent process.
     * Idempotent.
     *
     * This function attempts to gracefully terminate the agent process.
     * If the process does not stop
     * within a specified timeout (5 seconds), it is forcibly terminated.
     *
     * @return An `AgentStatus` object containing the process ID, any output generated up to the point of termination,
     * and the exit code of the process.
     */
    suspend fun stop(): AgentStatus = withContext(Dispatchers.IO) {
        val pid = process.pid()
        log.debug("Stopping agent process with pid $pid")
        if (!process.isAlive) {
            val output = process.inputReader().readAvailable()
            return@withContext AgentStatus(pid, output, process.exitValue())
        }

        process.destroy()
        val output = process.inputReader().readAvailable()
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            log.debug("Agent process did not stop within 5 seconds, terminating forcibly")
            process.destroyForcibly()
        }

        val exitCode = process.waitFor()
        return@withContext AgentStatus(pid, output, exitCode).also {
            log.debug("Agent process is stopped: {}", it)
        }
    }

    override fun close() {
        if (!process.isAlive) return
        process.destroyForcibly()
        process.waitFor()
        log.debug("Agent process is killed")
    }
}

private fun Reader.readAvailable(): String {
    val out = StringWriter()
    val buffer = CharArray(8 * 1024)
    while (ready()) {
        val chars = read(buffer)
        out.write(buffer, 0, chars)
    }

    return out.toString()
}