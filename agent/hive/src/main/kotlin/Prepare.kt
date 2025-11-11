package org.jetbrains.ifed.agent.hive

import kotlinx.cli.ArgType
import kotlinx.cli.ExperimentalCli
import kotlinx.cli.Subcommand
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.agent.core.AgentFetchContext
import org.jetbrains.ifed.agent.core.AgentFetcher
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.nio.file.Paths

@OptIn(ExperimentalCli::class)
class Prepare : Subcommand("prepare", "Fetch agent") {
    val log: Logger = LoggerFactory.getLogger(Prepare::class.java)
    val version by argument(ArgType.String, fullName = "version")
    val target by argument(ArgType.String, fullName = "target")

    override fun execute() {
        val fetchCtx = AgentFetchContext(
            version = version,
            checksum = emptyMap(),
            validateChecksum = false,
            repoUrl = "https://packages.jetbrains.team/files/p/fed/fedor/agent",
            target = Paths.get(target).toAbsolutePath(),
        )

        runBlocking {
            val agentFile = AgentFetcher(fetchCtx).fetch()
            log.info("Agent file fetched: $agentFile")
        }
    }
}