package org.jetbrains.ifed.assigner.service

import org.jetbrains.ifed.assigner.core.FleetPeers
import org.slf4j.LoggerFactory
import java.net.InetAddress
import java.net.UnknownHostException

class DnsFleetPeers(
  private val dnsName: String?,
  private val port: Int,
  private val scheme: String = "http",
) : FleetPeers {
  companion object {
    private val log = LoggerFactory.getLogger(DnsFleetPeers::class.java)
  }

  override fun urls(): List<String> {
    if (dnsName.isNullOrBlank()) return emptyList()
    return try {
      InetAddress.getAllByName(dnsName).map { "$scheme://${it.hostAddress}:$port" }.distinct()
    } catch (e: UnknownHostException) {
      log.warn("Unable to resolve peers DNS '{}': {}", dnsName, e.message)
      emptyList()
    }
  }
}
