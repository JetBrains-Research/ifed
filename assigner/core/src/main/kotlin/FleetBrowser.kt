package org.jetbrains.ifed.assigner.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.assigner.api.http.FleetFilter
import org.jetbrains.ifed.assigner.api.http.FleetSnapshot

fun interface FleetPeers {
  fun urls(): List<String>

  companion object {
    val NONE = FleetPeers { emptyList() }
  }
}

fun interface FleetPeerClient {
  suspend fun fetch(baseUrl: String, filter: FleetFilter): FleetSnapshot?

  companion object {
    val UNAVAILABLE = FleetPeerClient { _, _ -> null }
  }
}

class FleetBrowser(
  private val registry: AgentRegistry,
  private val peers: FleetPeers = FleetPeers.NONE,
  private val peerClient: FleetPeerClient = FleetPeerClient.UNAVAILABLE,
) {
  fun local(filter: FleetFilter): FleetSnapshot = FleetAggregator.localSnapshot(registry.snapshot(), filter)

  suspend fun browse(filter: FleetFilter): FleetSnapshot {
    val urls = withContext(Dispatchers.IO) { peers.urls() }
    if (urls.isEmpty()) return local(filter)
    val parts = coroutineScope { urls.map { async { peerClient.fetch(it, filter) } }.awaitAll() }
    return FleetAggregator.merge(parts.filterNotNull(), replicasTotal = urls.size)
  }
}
