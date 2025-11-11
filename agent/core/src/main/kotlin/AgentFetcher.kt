package org.jetbrains.ifed.agent.core

import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.utils.io.*
import io.ktor.utils.io.jvm.javaio.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.util.zip.GZIPInputStream
import kotlin.io.path.exists

data class AgentFetchContext(
    val version: String,
    val checksum: Map<String, String>, // platform -> checksum
    val repoUrl: String,
    val target: Path,
    val validateChecksum: Boolean = true,
    val fetchTimeout: Duration = Duration.ofSeconds(10),
    val fetchRetries: Int = 3,
)

internal suspend fun getPlatform(): String {
    val osName = System.getProperty("os.name").lowercase()
    if (osName.startsWith("windows")) {
        val arch = System.getProperty("os.arch")
        return "windows-$arch.exe"
    }

    val unixOsName = cmd("uname", "-s").lowercase()
    val unixArch = cmd("uname", "-m")
    val libc = if (osName == "linux") {
        val output = cmd("ldd", "--version")
        if (output.contains("musl")) ".musl" else ".glibc"
    } else {
        ""
    }

    return "$unixOsName$libc-$unixArch"
}

private suspend fun cmd(vararg args: Any): String = withContext(Dispatchers.IO) {
    val cmdArgs = args.map { it.toString() }
    val process = ProcessBuilder(args.map { it.toString() })
        .redirectOutput(ProcessBuilder.Redirect.PIPE)
        .redirectErrorStream(true)
        .start()

    val output = process.inputReader().readText().trim()
    val exitCode = process.waitFor()
    if (exitCode != 0) {
        val cmdLine = cmdArgs.joinToString(" ")
        throw Exception("'$cmdLine' has failed: $output")
    }

    return@withContext output
}


class AgentFetcher(private val ctx: AgentFetchContext) {
    companion object {
        val log: Logger = LoggerFactory.getLogger(AgentFetcher::class.java)
    }

    suspend fun fetch(): File { // todo: return checksum also
        log.debug("Fetching Federated Compute Agent with config: {}", ctx)
        val platform = getPlatform()
        val checksum = ctx.checksum[platform] ?: throw Exception("No checksum found for $platform")
        val agentPath = ctx.target
        if (agentPath.exists() && validateChecksum(checksum, agentPath.toFile())) {
            log.debug("Agent is already existed in {} and will be reused", agentPath)
            return agentPath.toFile()
        }

        val agentUrl = "${ctx.repoUrl}/${ctx.version}/agent-$platform.tar.gz"
        val agentFile = downloadAgent(agentUrl, agentPath)
        if (!validateChecksum(checksum, agentFile)) {
            agentFile.delete()
            throw Exception("Failed to validate checksum for Federated Compute Agent")
        }

        return agentFile
    }

    private suspend fun validateChecksum(expected: String, binary: File): Boolean = withContext(Dispatchers.IO) {
        if (!ctx.validateChecksum) {
            log.warn("Agent checksum validation skipped due to the given option")
            return@withContext true
        }

        val bytes = MessageDigest.getInstance("SHA-512").digest(binary.readBytes())
        val actual = bytes.toHex()
        return@withContext (actual == expected).also {
            log.debug("Agent checksum validation result: $it")
            if (!it) {
                log.warn("Agent checksum validation failed: expected $expected, actual $actual")
            }
        }
    }

    private suspend fun downloadAgent(url: String, target: Path): File {
        log.debug("Downloading Federated Compute Agent from {} to {}", url, target)
        makeHttpClient().use {
            val resp = it.get(url)
            if (!resp.status.isSuccess()) {
                throw Exception("Failed to download Federated Compute Agent from $url: ${resp.status}")
            }

            val channel = resp.bodyAsChannel()
            return unpack(channel, target).also { binary ->
                binary.setExecutable(true)
            }
        }
    }

    suspend fun unpack(channel: ByteReadChannel, target: Path): File = withContext(Dispatchers.IO) {
        log.debug("Unpacking Federated Compute Agent to {}", target)
        val stream = channel.toInputStream()
        if (target.exists()) {
            log.warn("File already exists and will be rewritten: $target")
            target.toFile().delete()
        }

        val targetDir = target.parent
        val targetCanonPath = target.toFile().canonicalPath
        GZIPInputStream(stream).use { gzip ->
            TarArchiveInputStream(gzip).use { tar ->
                var entry = tar.nextEntry
                while (entry != null) {
                    val tarPath = targetDir.resolve(entry.name).toFile().canonicalPath
                    if (tarPath == targetCanonPath && entry.isFile) {
                        Files.createDirectories(targetDir)
                        Files.copy(tar, target, StandardCopyOption.REPLACE_EXISTING)
                        log.debug("Federated Compute Agent unpacked successfully")
                        return@withContext target.toFile()
                    }

                    entry = tar.nextEntry
                }
            }
        }

        throw Exception("Failed to unpack Federated Compute Agent: ${target.fileName} not found in archive")
    }

    private fun makeHttpClient(): HttpClient = HttpClient(CIO) {
        expectSuccess = true
        install(HttpRequestRetry) {
            retryOnExceptionOrServerErrors(maxRetries = ctx.fetchRetries)
            exponentialDelay()
        }
        install(HttpTimeout) {
            connectTimeoutMillis = ctx.fetchTimeout.toMillis()
        }
        install(HttpRedirect) {}
    }
}