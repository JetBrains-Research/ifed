package org.jetbrains.ifed.assigner.core

import kotlinx.coroutines.CompletableDeferred
import org.jetbrains.ifed.assigner.api.http.FleetFilter
import org.jetbrains.ifed.assigner.api.http.FleetSnapshot
import org.jetbrains.ifed.common.types.Capabilities
import org.jetbrains.ifed.common.types.EngineCapabilities
import org.jetbrains.ifed.common.types.HardwareCapabilities
import org.jetbrains.ifed.common.types.SystemCapabilities
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.population.Version
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FleetAggregatorTest {

    private fun makeAgent(
        population: String = "us/east",
        version: Version = Version(1, 4, 0),
        runtimeVersion: Version = Version(2, 1, 0),
        kotlinEngine: Boolean? = true,
        pytorchEngine: Boolean? = null,
        pytorchBridge: String? = null,
        gpu: Boolean? = null,
        os: String? = "linux",
        arch: String? = "x86_64",
    ): WaitingAgent {
        val populations = IterationSearch.expandPopulation(population).toSet()
        return WaitingAgent(
            id = "agent-${population.replace("/", "-")}",
            population = population,
            populations = populations,
            version = version,
            runtimeVersion = runtimeVersion,
            capabilities = Capabilities(
                system = SystemCapabilities(os = os, arch = arch),
                hardware = HardwareCapabilities(gpu = gpu),
                engine = EngineCapabilities(kotlin = kotlinEngine, pytorch = pytorchEngine, pytorchBridge = pytorchBridge),
            ),
            capacity = 1,
            deferred = CompletableDeferred(),
        )
    }

    // ---- population filter ------------------------------------------------

    @Test
    fun `localSnapshot filters by exact population`() {
        val agent = makeAgent(population = "us/east")
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter(population = "us/east"))
        assertEquals(1, snap.totalAvailable)
    }

    @Test
    fun `localSnapshot population hierarchy matches parent segment`() {
        val agent = makeAgent(population = "us/east")
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter(population = "us"))
        assertEquals(1, snap.totalAvailable)
    }

    @Test
    fun `localSnapshot population hierarchy matches root slash`() {
        val agent = makeAgent(population = "us/east")
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter(population = "/"))
        assertEquals(1, snap.totalAvailable)
    }

    @Test
    fun `localSnapshot population hierarchy excludes different subtree`() {
        val agent = makeAgent(population = "us/east")
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter(population = "eu"))
        assertEquals(0, snap.totalAvailable)
    }

    @Test
    fun `localSnapshot null population filter matches every agent`() {
        val agents = listOf(makeAgent(population = "us/east"), makeAgent(population = "eu/west"))
        val snap = FleetAggregator.localSnapshot(agents, FleetFilter())
        assertEquals(2, snap.totalAvailable)
    }

    // ---- version range filter ---------------------------------------------

    @Test
    fun `localSnapshot version wildcard patch matches agent in range`() {
        val agent = makeAgent(version = Version(1, 4, 7))
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter(version = "1.4.*"))
        assertEquals(1, snap.totalAvailable)
    }

    @Test
    fun `localSnapshot version wildcard patch excludes agent outside range`() {
        val agent = makeAgent(version = Version(1, 3, 0))
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter(version = "1.4.*"))
        assertEquals(0, snap.totalAvailable)
    }

    @Test
    fun `localSnapshot open-ended version range matches agent above min`() {
        val agent = makeAgent(version = Version(2, 0, 0))
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter(version = "1.2.3.."))
        assertEquals(1, snap.totalAvailable)
    }

    @Test
    fun `localSnapshot open-ended version range excludes agent below min`() {
        val agent = makeAgent(version = Version(1, 2, 2))
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter(version = "1.2.3.."))
        assertEquals(0, snap.totalAvailable)
    }

    // ---- runtime-version range filter ------------------------------------

    @Test
    fun `localSnapshot runtimeVersion filter includes agent inside range`() {
        val agent = makeAgent(runtimeVersion = Version(2, 1, 0))
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter(runtimeVersion = "2.*"))
        assertEquals(1, snap.totalAvailable)
    }

    @Test
    fun `localSnapshot runtimeVersion filter excludes agent outside range`() {
        val agent = makeAgent(runtimeVersion = Version(1, 0, 0))
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter(runtimeVersion = "2.*"))
        assertEquals(0, snap.totalAvailable)
    }

    @Test
    fun `localSnapshot null runtimeVersion filter matches all agents`() {
        val agents = listOf(
            makeAgent(runtimeVersion = Version(1, 0, 0), population = "us/east"),
            makeAgent(runtimeVersion = Version(3, 0, 0), population = "eu/west"),
        )
        val snap = FleetAggregator.localSnapshot(agents, FleetFilter())
        assertEquals(2, snap.totalAvailable)
    }

    // ---- engine filter ----------------------------------------------------

    @Test
    fun `localSnapshot engine filter hard-matches pytorch only`() {
        val kotlinAgent = makeAgent(kotlinEngine = true, pytorchEngine = null)
        val snap = FleetAggregator.localSnapshot(listOf(kotlinAgent), FleetFilter(engine = ExecutionEngineType.PYTORCH))
        assertEquals(0, snap.totalAvailable)
    }

    @Test
    fun `localSnapshot engine filter includes pytorch agent`() {
        val pytorchAgent = makeAgent(kotlinEngine = null, pytorchEngine = true)
        val snap = FleetAggregator.localSnapshot(listOf(pytorchAgent), FleetFilter(engine = ExecutionEngineType.PYTORCH))
        assertEquals(1, snap.totalAvailable)
    }

    @Test
    fun `localSnapshot engine filter kotlin excludes pytorch-only agent`() {
        val pytorchAgent = makeAgent(kotlinEngine = null, pytorchEngine = true)
        val snap = FleetAggregator.localSnapshot(listOf(pytorchAgent), FleetFilter(engine = ExecutionEngineType.KOTLIN))
        assertEquals(0, snap.totalAvailable)
    }

    // ---- engineVersion set-membership filter --------------------------------

    @Test
    fun `localSnapshot engineVersion filter includes agent whose bridge is in the set`() {
        val agent = makeAgent(pytorchEngine = true, pytorchBridge = "9f3a1c")
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter(engineVersion = listOf("9f3a1c")))
        assertEquals(1, snap.totalAvailable)
    }

    @Test
    fun `localSnapshot engineVersion filter excludes agent whose bridge is not in the set`() {
        val agent = makeAgent(pytorchEngine = true, pytorchBridge = "deadbeef")
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter(engineVersion = listOf("9f3a1c")))
        assertEquals(0, snap.totalAvailable)
    }

    @Test
    fun `localSnapshot null engineVersion filter is unconstrained`() {
        val agent = makeAgent(pytorchEngine = true, pytorchBridge = "anything")
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter())
        assertEquals(1, snap.totalAvailable)
    }

    // ---- gpu filter -------------------------------------------------------

    @Test
    fun `localSnapshot gpu true filter excludes cpu-only agent`() {
        val cpuAgent = makeAgent(gpu = null)
        val snap = FleetAggregator.localSnapshot(listOf(cpuAgent), FleetFilter(gpu = true))
        assertEquals(0, snap.totalAvailable)
    }

    @Test
    fun `localSnapshot gpu true filter includes gpu agent`() {
        val gpuAgent = makeAgent(gpu = true)
        val snap = FleetAggregator.localSnapshot(listOf(gpuAgent), FleetFilter(gpu = true))
        assertEquals(1, snap.totalAvailable)
    }

    @Test
    fun `localSnapshot null gpu filter matches both gpu and cpu agents`() {
        val agents = listOf(makeAgent(gpu = true), makeAgent(gpu = null))
        val snap = FleetAggregator.localSnapshot(agents, FleetFilter())
        assertEquals(2, snap.totalAvailable)
    }

    // ---- os filter --------------------------------------------------------

    @Test
    fun `localSnapshot os filter includes matching agent`() {
        val agent = makeAgent(os = "linux")
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter(os = "linux"))
        assertEquals(1, snap.totalAvailable)
    }

    @Test
    fun `localSnapshot os filter excludes non-matching agent`() {
        val agent = makeAgent(os = "darwin")
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter(os = "linux"))
        assertEquals(0, snap.totalAvailable)
    }

    // ---- arch filter ------------------------------------------------------

    @Test
    fun `localSnapshot arch filter includes matching agent`() {
        val agent = makeAgent(arch = "x86_64")
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter(arch = "x86_64"))
        assertEquals(1, snap.totalAvailable)
    }

    @Test
    fun `localSnapshot arch filter excludes non-matching agent`() {
        val agent = makeAgent(arch = "aarch64")
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter(arch = "x86_64"))
        assertEquals(0, snap.totalAvailable)
    }

    // ---- bucketing --------------------------------------------------------

    @Test
    fun `localSnapshot byPopulation uses agent primary population`() {
        val agent = makeAgent(population = "us/east")
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter())
        assertEquals(mapOf("us/east" to 1), snap.byPopulation)
    }

    @Test
    fun `localSnapshot byVersion uses agent version string`() {
        val agent = makeAgent(version = Version(1, 4, 0))
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter())
        assertEquals(mapOf("1.4.0" to 1), snap.byVersion)
    }

    @Test
    fun `localSnapshot byEngine dual-engine agent increments both kotlin and pytorch bridge key`() {
        val dualAgent = makeAgent(kotlinEngine = true, pytorchEngine = true, pytorchBridge = "9f3a1c")
        val snap = FleetAggregator.localSnapshot(listOf(dualAgent), FleetFilter())
        assertEquals(1, snap.byEngine["kotlin"])
        assertEquals(1, snap.byEngine["pytorch:9f3a1c"])
        // sum exceeds totalAvailable — exactly the documented behaviour
        assertTrue((snap.byEngine.values.sum()) > snap.totalAvailable)
    }

    @Test
    fun `localSnapshot byGpu keys are gpu and cpu`() {
        val gpuAgent = makeAgent(gpu = true)
        val cpuAgent = makeAgent(gpu = null, population = "eu/west")
        val snap = FleetAggregator.localSnapshot(listOf(gpuAgent, cpuAgent), FleetFilter())
        assertEquals(1, snap.byGpu["gpu"])
        assertEquals(1, snap.byGpu["cpu"])
    }

    @Test
    fun `localSnapshot byOs null os maps to unknown`() {
        val agent = makeAgent(os = null)
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter())
        assertEquals(1, snap.byOs["unknown"])
    }

    @Test
    fun `localSnapshot byEngine counts pytorch agents by bridge id as pytorch colon bridge`() {
        val agentA = makeAgent(population = "us/east", pytorchEngine = true, pytorchBridge = "9f3a1c")
        val agentB = makeAgent(population = "eu/west", pytorchEngine = true, pytorchBridge = "9f3a1c")
        val agentC = makeAgent(population = "ap/south", pytorchEngine = true, pytorchBridge = "aabbcc")
        val snap = FleetAggregator.localSnapshot(listOf(agentA, agentB, agentC), FleetFilter())
        assertEquals(2, snap.byEngine["pytorch:9f3a1c"])
        assertEquals(1, snap.byEngine["pytorch:aabbcc"])
    }

    @Test
    fun `localSnapshot byEngine counts pytorch agent with null bridge under plain pytorch key`() {
        val agent = makeAgent(pytorchEngine = true, pytorchBridge = null)
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter())
        assertEquals(1, snap.byEngine["pytorch"])
    }

    @Test
    fun `localSnapshot byRuntimeVersion counts agents by runtimeVersion string`() {
        val agentA = makeAgent(population = "us/east", runtimeVersion = Version(2, 1, 0))
        val agentB = makeAgent(population = "eu/west", runtimeVersion = Version(2, 1, 0))
        val agentC = makeAgent(population = "ap/south", runtimeVersion = Version(2, 0, 0))
        val snap = FleetAggregator.localSnapshot(listOf(agentA, agentB, agentC), FleetFilter())
        assertEquals(2, snap.byRuntimeVersion["2.1.0"])
        assertEquals(1, snap.byRuntimeVersion["2.0.0"])
    }

    // ---- empty agent list -------------------------------------------------

    @Test
    fun `localSnapshot empty agent list returns all-zero snapshot`() {
        val snap = FleetAggregator.localSnapshot(emptyList(), FleetFilter())
        assertEquals(0, snap.totalAvailable)
        assertEquals(1, snap.replicasReached)
        assertEquals(1, snap.replicasTotal)
        assertTrue(snap.byPopulation.isEmpty())
        assertTrue(snap.byVersion.isEmpty())
        assertTrue(snap.byEngine.isEmpty())
        assertTrue(snap.byRuntimeVersion.isEmpty())
        assertTrue(snap.byGpu.isEmpty())
        assertTrue(snap.byOs.isEmpty())
    }

    // ---- replicas in local snapshot ---------------------------------------

    @Test
    fun `localSnapshot always returns replicasReached 1 and replicasTotal 1`() {
        val snap = FleetAggregator.localSnapshot(listOf(makeAgent()), FleetFilter())
        assertEquals(1, snap.replicasReached)
        assertEquals(1, snap.replicasTotal)
    }

    // ---- merge ------------------------------------------------------------

    @Test
    fun `merge sums totalAvailable across parts`() {
        val p1 = snap(total = 3)
        val p2 = snap(total = 5)
        val merged = FleetAggregator.merge(listOf(p1, p2), replicasTotal = 2)
        assertEquals(8, merged.totalAvailable)
    }

    @Test
    fun `merge replicasReached equals parts size`() {
        val merged = FleetAggregator.merge(listOf(snap(), snap(), snap()), replicasTotal = 5)
        assertEquals(3, merged.replicasReached)
    }

    @Test
    fun `merge replicasTotal equals passed argument`() {
        val merged = FleetAggregator.merge(listOf(snap()), replicasTotal = 7)
        assertEquals(7, merged.replicasTotal)
    }

    @Test
    fun `merge sums byPopulation key-wise across parts`() {
        val p1 = snap(byPopulation = mapOf("us/east" to 2, "eu/west" to 1))
        val p2 = snap(byPopulation = mapOf("us/east" to 3))
        val merged = FleetAggregator.merge(listOf(p1, p2), replicasTotal = 2)
        assertEquals(5, merged.byPopulation["us/east"])
        assertEquals(1, merged.byPopulation["eu/west"])
    }

    @Test
    fun `merge with empty parts list returns zero snapshot`() {
        val merged = FleetAggregator.merge(emptyList(), replicasTotal = 3)
        assertEquals(0, merged.totalAvailable)
        assertEquals(0, merged.replicasReached)
        assertEquals(3, merged.replicasTotal)
        assertTrue(merged.byPopulation.isEmpty())
    }

    @Test
    fun `merge sums byEngine across parts including dual-engine and pytorch bridge keys`() {
        val p1 = snap(byEngine = mapOf("kotlin" to 2, "pytorch:9f3a1c" to 1))
        val p2 = snap(byEngine = mapOf("kotlin" to 1, "pytorch:9f3a1c" to 3, "pytorch:aabbcc" to 1))
        val merged = FleetAggregator.merge(listOf(p1, p2), replicasTotal = 2)
        assertEquals(3, merged.byEngine["kotlin"])
        assertEquals(4, merged.byEngine["pytorch:9f3a1c"])
        assertEquals(1, merged.byEngine["pytorch:aabbcc"])
    }

    @Test
    fun `merge sums byGpu key-wise`() {
        val p1 = snap(byGpu = mapOf("gpu" to 2, "cpu" to 1))
        val p2 = snap(byGpu = mapOf("gpu" to 1, "cpu" to 4))
        val merged = FleetAggregator.merge(listOf(p1, p2), replicasTotal = 2)
        assertEquals(3, merged.byGpu["gpu"])
        assertEquals(5, merged.byGpu["cpu"])
    }

    @Test
    fun `merge sums byOs key-wise`() {
        val p1 = snap(byOs = mapOf("linux" to 3, "darwin" to 1))
        val p2 = snap(byOs = mapOf("linux" to 2, "unknown" to 1))
        val merged = FleetAggregator.merge(listOf(p1, p2), replicasTotal = 2)
        assertEquals(5, merged.byOs["linux"])
        assertEquals(1, merged.byOs["darwin"])
        assertEquals(1, merged.byOs["unknown"])
    }

    @Test
    fun `merge sums byRuntimeVersion key-wise across parts`() {
        val p1 = snap(byRuntimeVersion = mapOf("2.1.0" to 3, "2.0.0" to 1))
        val p2 = snap(byRuntimeVersion = mapOf("2.1.0" to 2, "1.9.0" to 4))
        val merged = FleetAggregator.merge(listOf(p1, p2), replicasTotal = 2)
        assertEquals(5, merged.byRuntimeVersion["2.1.0"])
        assertEquals(1, merged.byRuntimeVersion["2.0.0"])
        assertEquals(4, merged.byRuntimeVersion["1.9.0"])
    }

    @Test
    fun `merge with empty byRuntimeVersion parts produces empty map`() {
        val merged = FleetAggregator.merge(listOf(snap(), snap()), replicasTotal = 2)
        assertTrue(merged.byRuntimeVersion.isEmpty())
    }

    // ---- helpers ----------------------------------------------------------

    private fun snap(
        total: Int = 0,
        byPopulation: Map<String, Int> = emptyMap(),
        byVersion: Map<String, Int> = emptyMap(),
        byEngine: Map<String, Int> = emptyMap(),
        byRuntimeVersion: Map<String, Int> = emptyMap(),
        byGpu: Map<String, Int> = emptyMap(),
        byOs: Map<String, Int> = emptyMap(),
    ) = FleetSnapshot(
        totalAvailable = total,
        replicasReached = 1,
        replicasTotal = 1,
        byPopulation = byPopulation,
        byVersion = byVersion,
        byEngine = byEngine,
        byRuntimeVersion = byRuntimeVersion,
        byGpu = byGpu,
        byOs = byOs,
    )
}
