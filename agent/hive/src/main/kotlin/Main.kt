package org.jetbrains.ifed.agent.hive

import kotlinx.cli.*
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.agent.core.AgentFetchContext
import org.jetbrains.ifed.agent.core.AgentFetcher
import org.slf4j.LoggerFactory
import java.nio.file.Paths

const val AGENT_BIN_PATH = "/app/agent"

@OptIn(ExperimentalCli::class)
fun main(args: Array<String>) {
    val parser = ArgParser("hive")

    class Prepare : Subcommand("prepare", "Fetch agent") {
        val log = LoggerFactory.getLogger(Prepare::class.java)
        val target by option(ArgType.String, fullName = "target").required()

        override fun execute() {
            val fetchCtx = AgentFetchContext(
                version = "0.0.14",
                checksum = mapOf(
                    "darwin-arm64" to "16a3ba81eb9883c30e6e1aad3ea8af0ce8db18c162775a3676aa812419e2b1170b8a3bb2df48a82d5e1bcbc925fb8c9c3f37f959cf7d6c364008dcbbbd7be7c3",
                    "linux.glibc-x86_64" to "d4477fb90a60326a11f834b606f20be553aada39cd67fdc238e653cc176d3cf7cbb228e22e8ac9bdfcda4f4ce65a494fdda899632d4b4c5f00d8d7a8e1654db5",
                    "linux.glibc-aarch64" to "5a577935c815eee50fc370f5349f64de36fa9ac806136dafdb53e163a6f09d380fc0d77fd0c4b9b6f19a5f28c9d6cfe2f341ef7849cf2da16936dc426156685c",
                ),
                repoUrl = "https://packages.jetbrains.team/files/p/fed/fedor/agent",
                target = Paths.get(target).toAbsolutePath(),
            )

            runBlocking {
                log.info("Fetching agent with context: $fetchCtx")
                val agentFile = AgentFetcher(fetchCtx).fetch()
                log.info("Agent file fetched: $agentFile")
            }
        }
    }

    val prepare = Prepare()
    parser.subcommands(prepare)
    parser.parse(args)
}