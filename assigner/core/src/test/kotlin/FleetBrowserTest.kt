package org.jetbrains.ifed.assigner.core

import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.assigner.api.http.AgentTaskRequest
import org.jetbrains.ifed.assigner.api.http.FleetFilter
import org.jetbrains.ifed.assigner.api.http.FleetSnapshot
import org.jetbrains.ifed.common.types.Capabilities
import org.jetbrains.ifed.common.types.EngineCapabilities
import org.jetbrains.ifed.population.Version
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FleetBrowserTest {

    private fun makeRegistry(vararg populations: String): AgentRegistry {
        val registry = AgentRegistry(maxCapacity = 1000)
        for (population in populations) {
            registry.register(
                AgentTaskRequest(
                    population = population,
                    version = Version(1, 0, 0),
                    runtimeVersion = Version(2, 1, 0),
                    capabilities = Capabilities(engine = EngineCapabilities(kotlin = true)),
                )
            )
        }
        return registry
    }

    private fun emptySnap(replicasReached: Int = 1, replicasTotal: Int = 1) = FleetSnapshot(
        totalAvailable = 0,
        replicasReached = replicasReached,
        replicasTotal = replicasTotal,
        byPopulation = emptyMap(),
        byVersion = emptyMap(),
        byEngine = emptyMap(),
        byRuntimeVersion = emptyMap(),
        byGpu = emptyMap(),
        byOs = emptyMap(),
        byDataset = emptyMap(),
        schemas = emptyMap(),
    )

    // ---- no peers ---------------------------------------------------------

    @Test
    fun `browse with no peers returns local snapshot`() = runTest {
        val registry = makeRegistry("us/east")
        val browser = FleetBrowser(registry, FleetPeers.NONE, FleetPeerClient.UNAVAILABLE)
        val snap = browser.browse(FleetFilter())
        assertEquals(1, snap.totalAvailable)
        assertEquals(1, snap.replicasReached)
        assertEquals(1, snap.replicasTotal)
    }

    @Test
    fun `browse with no peers on empty registry returns zero total`() = runTest {
        val browser = FleetBrowser(AgentRegistry(100), FleetPeers.NONE, FleetPeerClient.UNAVAILABLE)
        val snap = browser.browse(FleetFilter())
        assertEquals(0, snap.totalAvailable)
        assertEquals(1, snap.replicasReached)
        assertEquals(1, snap.replicasTotal)
    }

    // ---- fake peers -------------------------------------------------------

    @Test
    fun `browse with 3 peers sums counts from all peers`() = runTest {
        val registry = AgentRegistry(100) // local registry is empty; peer snapshots provide all counts
        val peerUrls = listOf("http://pod-1:8000", "http://pod-2:8000", "http://pod-3:8000")
        val peers = FleetPeers { peerUrls }
        val peerClient = FleetPeerClient { _, _ ->
            FleetSnapshot(
                totalAvailable = 2,
                replicasReached = 1,
                replicasTotal = 1,
                byPopulation = mapOf("us/east" to 2),
                byVersion = mapOf("1.0.0" to 2),
                byEngine = mapOf("kotlin" to 2),
                byRuntimeVersion = mapOf("2.1.0" to 2),
                byGpu = mapOf("cpu" to 2),
                byOs = mapOf("linux" to 2),
                byDataset = emptyMap(),
                schemas = emptyMap(),
            )
        }
        val browser = FleetBrowser(registry, peers, peerClient)
        val snap = browser.browse(FleetFilter())
        assertEquals(6, snap.totalAvailable)
        assertEquals(3, snap.replicasReached)
        assertEquals(3, snap.replicasTotal)
        assertEquals(6, snap.byPopulation["us/east"])
    }

    @Test
    fun `browse with 3 peers replicasTotal equals peer url count`() = runTest {
        val registry = AgentRegistry(100)
        val peerUrls = listOf("http://pod-1:8000", "http://pod-2:8000", "http://pod-3:8000")
        val peers = FleetPeers { peerUrls }
        val peerClient = FleetPeerClient { _, _ -> emptySnap() }
        val browser = FleetBrowser(registry, peers, peerClient)
        val snap = browser.browse(FleetFilter())
        assertEquals(3, snap.replicasTotal)
    }

    // ---- peer failure -----------------------------------------------------

    @Test
    fun `browse when one peer returns null reduces replicasReached`() = runTest {
        val registry = AgentRegistry(100)
        val urls = listOf("http://pod-a:8000", "http://pod-b:8000", "http://pod-c:8000")
        val peers = FleetPeers { urls }
        var callCount = 0
        val peerClient = FleetPeerClient { _, _ ->
            callCount++
            // second call simulates failure
            if (callCount == 2) null else emptySnap()
        }
        val browser = FleetBrowser(registry, peers, peerClient)
        val snap = browser.browse(FleetFilter())
        assertEquals(3, snap.replicasTotal)
        assertTrue(snap.replicasReached < snap.replicasTotal)
        assertEquals(2, snap.replicasReached)
    }

    @Test
    fun `browse when one peer returns null surviving counts still summed`() = runTest {
        val registry = AgentRegistry(100)
        val urls = listOf("http://pod-a:8000", "http://pod-b:8000", "http://pod-c:8000")
        val peers = FleetPeers { urls }
        var callCount = 0
        val peerClient = FleetPeerClient { _, _ ->
            callCount++
            if (callCount == 1) null
            else FleetSnapshot(
                totalAvailable = 4,
                replicasReached = 1,
                replicasTotal = 1,
                byPopulation = emptyMap(),
                byVersion = emptyMap(),
                byEngine = emptyMap(),
                byRuntimeVersion = emptyMap(),
                byGpu = emptyMap(),
                byOs = emptyMap(),
                byDataset = emptyMap(),
                schemas = emptyMap(),
            )
        }
        val browser = FleetBrowser(registry, peers, peerClient)
        val snap = browser.browse(FleetFilter())
        // 2 surviving peers × 4 each
        assertEquals(8, snap.totalAvailable)
    }

    // ---- local() helper ---------------------------------------------------

    @Test
    fun `local returns snapshot without scatter-gather`() {
        val registry = makeRegistry("eu/north")
        val browser = FleetBrowser(registry, FleetPeers.NONE, FleetPeerClient.UNAVAILABLE)
        val snap = browser.local(FleetFilter())
        assertEquals(1, snap.totalAvailable)
        assertEquals(1, snap.replicasReached)
        assertEquals(1, snap.replicasTotal)
    }
}
