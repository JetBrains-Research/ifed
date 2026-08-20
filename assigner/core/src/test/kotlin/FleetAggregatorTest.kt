package org.jetbrains.ifed.assigner.core

import kotlinx.coroutines.CompletableDeferred
import org.jetbrains.ifed.assigner.api.http.DatasetDescriptor
import org.jetbrains.ifed.assigner.api.http.FleetFilter
import org.jetbrains.ifed.assigner.api.http.FleetSnapshot
import org.jetbrains.ifed.assigner.api.http.MAX_DATASET_KEYS
import org.jetbrains.ifed.common.types.Capabilities
import org.jetbrains.ifed.common.types.EngineCapabilities
import org.jetbrains.ifed.common.types.HardwareCapabilities
import org.jetbrains.ifed.common.types.SystemCapabilities
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.population.Version
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FleetAggregatorTest {

    private fun makeAgent(
        population: String = "us/east",
        version: Version = Version(1, 4, 0),
        runtimeVersion: Version = Version(2, 1, 0),
        kotlinEngine: Boolean? = true,
        pytorchEngine: Boolean? = null,
        pytorchAbi: String? = null,
        gpu: Boolean? = null,
        os: String? = "linux",
        arch: String? = "x86_64",
        datasets: List<DatasetDescriptor> = emptyList(),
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
                engine = EngineCapabilities(kotlin = kotlinEngine, pytorch = pytorchEngine, pytorchAbi = pytorchAbi),
            ),
            capacity = 1,
            datasets = datasets,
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
        val agent = makeAgent(pytorchEngine = true, pytorchAbi = "2.0.0")
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter(engineVersion = listOf("2.0.0")))
        assertEquals(1, snap.totalAvailable)
    }

    @Test
    fun `localSnapshot engineVersion filter excludes agent whose bridge is not in the set`() {
        val agent = makeAgent(pytorchEngine = true, pytorchAbi = "3.0.0")
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter(engineVersion = listOf("2.0.0")))
        assertEquals(0, snap.totalAvailable)
    }

    @Test
    fun `localSnapshot null engineVersion filter is unconstrained`() {
        val agent = makeAgent(pytorchEngine = true, pytorchAbi = "2.0.0")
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
        val dualAgent = makeAgent(kotlinEngine = true, pytorchEngine = true, pytorchAbi = "2.0.0")
        val snap = FleetAggregator.localSnapshot(listOf(dualAgent), FleetFilter())
        assertEquals(1, snap.byEngine["kotlin"])
        assertEquals(1, snap.byEngine["pytorch:2.0.0"])
        // sum exceeds totalAvailable — exactly the documented behaviour
        assertTrue((snap.byEngine.values.sum()) > snap.totalAvailable)
    }

    @Test
    fun `localSnapshot byGpu keys are yes and no`() {
        val gpuAgent = makeAgent(gpu = true)
        val cpuAgent = makeAgent(gpu = null, population = "eu/west")
        val snap = FleetAggregator.localSnapshot(listOf(gpuAgent, cpuAgent), FleetFilter())
        assertEquals(1, snap.byGpu["yes"])
        assertEquals(1, snap.byGpu["no"])
    }

    @Test
    fun `localSnapshot byOs null os maps to unknown`() {
        val agent = makeAgent(os = null)
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter())
        assertEquals(1, snap.byOs["unknown"])
    }

    @Test
    fun `localSnapshot byEngine counts pytorch agents by bridge id as pytorch colon bridge`() {
        val agentA = makeAgent(population = "us/east", pytorchEngine = true, pytorchAbi = "2.0.0")
        val agentB = makeAgent(population = "eu/west", pytorchEngine = true, pytorchAbi = "2.0.0")
        val agentC = makeAgent(population = "ap/south", pytorchEngine = true, pytorchAbi = "1.0.0")
        val snap = FleetAggregator.localSnapshot(listOf(agentA, agentB, agentC), FleetFilter())
        assertEquals(2, snap.byEngine["pytorch:2.0.0"])
        assertEquals(1, snap.byEngine["pytorch:1.0.0"])
    }

    @Test
    fun `localSnapshot byEngine reports an undeclared abi as pytorch null, not as bare pytorch`() {
        val agent = makeAgent(pytorchEngine = true, pytorchAbi = null)
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter())
        assertEquals(1, snap.byEngine["pytorch:null"])
        assertEquals(null, snap.byEngine["pytorch"], "a bare key would read as 'any version'")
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
        val p1 = snap(byEngine = mapOf("kotlin" to 2, "pytorch:2.0.0" to 1))
        val p2 = snap(byEngine = mapOf("kotlin" to 1, "pytorch:2.0.0" to 3, "pytorch:1.0.0" to 1))
        val merged = FleetAggregator.merge(listOf(p1, p2), replicasTotal = 2)
        assertEquals(3, merged.byEngine["kotlin"])
        assertEquals(4, merged.byEngine["pytorch:2.0.0"])
        assertEquals(1, merged.byEngine["pytorch:1.0.0"])
    }

    @Test
    fun `merge sums byGpu key-wise`() {
        val p1 = snap(byGpu = mapOf("yes" to 2, "no" to 1))
        val p2 = snap(byGpu = mapOf("yes" to 1, "no" to 4))
        val merged = FleetAggregator.merge(listOf(p1, p2), replicasTotal = 2)
        assertEquals(3, merged.byGpu["yes"])
        assertEquals(5, merged.byGpu["no"])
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

    // ---- byDataset aggregation --------------------------------------------

    @Test
    fun `localSnapshot byDataset counts only matched agents descriptors`() {
        val matched = makeAgent(
            population = "us/east",
            datasets = listOf(DatasetDescriptor("Train", "v1", mapOf("x" to "float32"))),
        )
        val unmatched = makeAgent(
            population = "eu/west",
            datasets = listOf(DatasetDescriptor("Train", "v1", mapOf("x" to "float32"))),
        )
        val snap = FleetAggregator.localSnapshot(listOf(matched, unmatched), FleetFilter(population = "us/east"))
        assertEquals(1, snap.byDataset["Train:v1"])
    }

    @Test
    fun `localSnapshot byDataset key is name-at-version`() {
        val agent = makeAgent(
            datasets = listOf(DatasetDescriptor("Iris", "abc123", mapOf("sepal_length" to "float32"))),
        )
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter())
        assertEquals(1, snap.byDataset["Iris:abc123"])
    }

    @Test
    fun `localSnapshot byDataset counts multiple descriptors per agent`() {
        val agent = makeAgent(
            datasets = listOf(
                DatasetDescriptor("Train", "v1", mapOf("x" to "float32")),
                DatasetDescriptor("Val", "v1", mapOf("x" to "float32")),
            ),
        )
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter())
        assertEquals(1, snap.byDataset["Train:v1"])
        assertEquals(1, snap.byDataset["Val:v1"])
    }

    @Test
    fun `localSnapshot byDataset sums across multiple agents holding the same dataset`() {
        val a1 = makeAgent(population = "us/east", datasets = listOf(DatasetDescriptor("Train", "v1", emptyMap())))
        val a2 = makeAgent(population = "eu/west", datasets = listOf(DatasetDescriptor("Train", "v1", emptyMap())))
        val snap = FleetAggregator.localSnapshot(listOf(a1, a2), FleetFilter())
        assertEquals(2, snap.byDataset["Train:v1"])
    }

    @Test
    fun `localSnapshot byDataset is empty when no agent has descriptors`() {
        val agent = makeAgent(datasets = emptyList())
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter())
        assertTrue(snap.byDataset.isEmpty())
    }

    @Test
    fun `localSnapshot byDataset is capped at MAX_DATASET_KEYS keeping highest counts`() {
        val many = (1..MAX_DATASET_KEYS + 5).map { DatasetDescriptor("D$it", "v1", emptyMap()) }
        val a1 = makeAgent(population = "us/east", datasets = many)
        // D1:v1 reported by a second agent → count 2, must survive the top-N-by-count cap.
        val a2 = makeAgent(population = "eu/west", datasets = listOf(DatasetDescriptor("D1", "v1", emptyMap())))
        val snap = FleetAggregator.localSnapshot(listOf(a1, a2), FleetFilter())
        assertEquals(MAX_DATASET_KEYS, snap.byDataset.size)
        assertEquals(2, snap.byDataset["D1:v1"])
    }

    // ---- dataset selector narrowing ----------------------------------------------
    // Selecting a dataset both narrows the agent set and scopes `schemas` to it — one concept,
    // which is what these tests pin down.

    @Test
    fun `dataset selector keeps only agents holding the dataset`() {
        val holder = makeAgent(datasets = listOf(DatasetDescriptor("Iris", "v1", mapOf("x" to "float32"))))
        val other = makeAgent(datasets = listOf(DatasetDescriptor("Train", "v1", mapOf("x" to "float32"))))
        val snap = FleetAggregator.localSnapshot(listOf(holder, other), FleetFilter(datasets = listOf("Iris")))
        assertEquals(1, snap.totalAvailable)
    }

    @Test
    fun `dataset selector without a version pin matches any version`() {
        val v1 = makeAgent(datasets = listOf(DatasetDescriptor("Iris", "v1", emptyMap())))
        val v2 = makeAgent(datasets = listOf(DatasetDescriptor("Iris", "v2", emptyMap())))
        val snap = FleetAggregator.localSnapshot(listOf(v1, v2), FleetFilter(datasets = listOf("Iris")))
        assertEquals(2, snap.totalAvailable)
    }

    @Test
    fun `dataset selector with a version pin matches only that version`() {
        val v1 = makeAgent(datasets = listOf(DatasetDescriptor("Iris", "v1", emptyMap())))
        val v2 = makeAgent(datasets = listOf(DatasetDescriptor("Iris", "v2", emptyMap())))
        val snap = FleetAggregator.localSnapshot(listOf(v1, v2), FleetFilter(datasets = listOf("Iris:v2")))
        assertEquals(1, snap.totalAvailable)
        assertEquals(1, snap.byDataset["Iris:v2"])
        assertNull(snap.byDataset["Iris:v1"])
    }

    @Test
    fun `dataset selector narrows every breakdown, not just the count`() {
        val holder = makeAgent(population = "us/east", datasets = listOf(DatasetDescriptor("Iris", "v1", emptyMap())))
        val other = makeAgent(population = "eu/west", datasets = listOf(DatasetDescriptor("Train", "v1", emptyMap())))
        val snap = FleetAggregator.localSnapshot(listOf(holder, other), FleetFilter(datasets = listOf("Iris")))
        assertEquals(mapOf("us/east" to 1), snap.byPopulation)
        assertNull(snap.byDataset["Train:v1"])
    }

    @Test
    fun `dataset selector matching no agent yields an empty snapshot rather than everything`() {
        val agent = makeAgent(datasets = listOf(DatasetDescriptor("Iris", "v1", emptyMap())))
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter(datasets = listOf("Missing")))
        assertEquals(0, snap.totalAvailable)
        assertTrue(snap.byDataset.isEmpty())
        assertTrue(snap.byPopulation.isEmpty())
    }

    @Test
    fun `dataset selector shows co-held datasets of the matched agents`() {
        val agent = makeAgent(
            datasets = listOf(
                DatasetDescriptor("Iris", "v1", emptyMap()),
                DatasetDescriptor("Labels", "v1", emptyMap()),
            ),
        )
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter(datasets = listOf("Iris")))
        // Narrowing is per-agent, so the other datasets that agent holds stay visible.
        assertEquals(1, snap.byDataset["Labels:v1"])
    }

    @Test
    fun `dataset selector composes with the other filters`() {
        val wanted = makeAgent(population = "us/east", datasets = listOf(DatasetDescriptor("Iris", "v1", emptyMap())))
        val wrongPop = makeAgent(population = "eu/west", datasets = listOf(DatasetDescriptor("Iris", "v1", emptyMap())))
        val snap = FleetAggregator.localSnapshot(
            listOf(wanted, wrongPop),
            FleetFilter(population = "us/east", datasets = listOf("Iris")),
        )
        assertEquals(1, snap.totalAvailable)
    }

    @Test
    fun `selecting a dataset both narrows the agents and describes it`() {
        val holder = makeAgent(datasets = listOf(DatasetDescriptor("Iris", "v1", mapOf("x" to "float32"))))
        val other = makeAgent(datasets = listOf(DatasetDescriptor("Train", "v1", emptyMap())))
        val snap = FleetAggregator.localSnapshot(listOf(holder, other), FleetFilter(datasets = listOf("Iris")))
        assertEquals(1, snap.totalAvailable)
        assertEquals(mapOf("x" to "float32"), snap.schemas["Iris:v1"])
    }

    @Test
    fun `multiple dataset selectors AND together`() {
        val both = makeAgent(
            population = "us/east",
            datasets = listOf(DatasetDescriptor("Iris", "v1", emptyMap()), DatasetDescriptor("Labels", "v1", emptyMap())),
        )
        val onlyOne = makeAgent(population = "eu/west", datasets = listOf(DatasetDescriptor("Iris", "v1", emptyMap())))
        val snap = FleetAggregator.localSnapshot(
            listOf(both, onlyOne),
            FleetFilter(datasets = listOf("Iris", "Labels")),
        )
        assertEquals(1, snap.totalAvailable)
        assertEquals(mapOf("us/east" to 1), snap.byPopulation)
    }

    @Test
    fun `multiple dataset selectors describe every one of them`() {
        val agent = makeAgent(
            datasets = listOf(
                DatasetDescriptor("Iris", "v1", mapOf("x" to "float32")),
                DatasetDescriptor("Labels", "v1", mapOf("y" to "int32")),
            ),
        )
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter(datasets = listOf("Iris", "Labels")))
        assertEquals(mapOf("x" to "float32"), snap.schemas["Iris:v1"])
        assertEquals(mapOf("y" to "int32"), snap.schemas["Labels:v1"])
    }

    @Test
    fun `describeAll describes every dataset without narrowing the agents`() {
        val a = makeAgent(population = "us/east", datasets = listOf(DatasetDescriptor("Iris", "v1", mapOf("x" to "float32"))))
        val b = makeAgent(population = "eu/west", datasets = listOf(DatasetDescriptor("Labels", "v1", mapOf("y" to "int32"))))
        val snap = FleetAggregator.localSnapshot(listOf(a, b), FleetFilter(describeAll = true))
        assertEquals(2, snap.totalAvailable)
        assertEquals(mapOf("x" to "float32"), snap.schemas["Iris:v1"])
        assertEquals(mapOf("y" to "int32"), snap.schemas["Labels:v1"])
    }

    @Test
    fun `describeAll still respects the other filters`() {
        val a = makeAgent(population = "us/east", datasets = listOf(DatasetDescriptor("Iris", "v1", mapOf("x" to "float32"))))
        val b = makeAgent(population = "eu/west", datasets = listOf(DatasetDescriptor("Labels", "v1", mapOf("y" to "int32"))))
        val snap = FleetAggregator.localSnapshot(listOf(a, b), FleetFilter(population = "us/east", describeAll = true))
        assertEquals(1, snap.totalAvailable)
        assertTrue(snap.schemas.containsKey("Iris:v1"))
        assertFalse(snap.schemas.containsKey("Labels:v1"), "excluded agents' schemas must not leak")
    }

    @Test
    fun `schemas stay empty when neither a selector nor describeAll is given`() {
        val agent = makeAgent(datasets = listOf(DatasetDescriptor("Iris", "v1", mapOf("x" to "float32"))))
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter())
        assertTrue(snap.schemas.isEmpty(), "schemas are opt-in; they must not ride along on every browse")
    }

    @Test
    fun `an unselected dataset is counted but not described`() {
        val agent = makeAgent(
            datasets = listOf(
                DatasetDescriptor("Iris", "v1", mapOf("x" to "float32")),
                DatasetDescriptor("Labels", "v1", mapOf("y" to "int32")),
            ),
        )
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter(datasets = listOf("Iris")))
        assertEquals(1, snap.byDataset["Labels:v1"])
        assertFalse(snap.schemas.containsKey("Labels:v1"))
    }

    @Test
    fun `a malformed dataset selector is rejected`() {
        val agent = makeAgent(datasets = listOf(DatasetDescriptor("Iris", "v1", emptyMap())))
        assertFailsWith<IllegalArgumentException> {
            FleetAggregator.localSnapshot(listOf(agent), FleetFilter(datasets = listOf(":v1")))
        }
        assertFailsWith<IllegalArgumentException> {
            FleetAggregator.localSnapshot(listOf(agent), FleetFilter(datasets = listOf("Iris:")))
        }
    }

    // ---- schemas population -----------------------------------------------

    @Test
    fun `localSnapshot schemas empty when no dataset is selected`() {
        val agent = makeAgent(datasets = listOf(DatasetDescriptor("Train", "v1", mapOf("x" to "float32"))))
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter())
        assertTrue(snap.schemas.isEmpty())
    }

    @Test
    fun `localSnapshot schemas populated when filter dataset matches by name`() {
        val agent = makeAgent(datasets = listOf(DatasetDescriptor("Train", "v1", mapOf("x" to "float32"))))
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter(datasets = listOf("Train")))
        assertEquals(mapOf("x" to "float32"), snap.schemas["Train:v1"])
    }

    @Test
    fun `localSnapshot schemas populated when filter dataset matches pinned version`() {
        val agent = makeAgent(
            datasets = listOf(
                DatasetDescriptor("Train", "v1", mapOf("x" to "float32")),
                DatasetDescriptor("Train", "v2", mapOf("x" to "int32")),
            ),
        )
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter(datasets = listOf("Train:v1")))
        assertEquals(mapOf("x" to "float32"), snap.schemas["Train:v1"])
        assertFalse(snap.schemas.containsKey("Train:v2"))
    }

    @Test
    fun `localSnapshot schemas excludes non-matching dataset name`() {
        val agent = makeAgent(datasets = listOf(DatasetDescriptor("Val", "v1", mapOf("y" to "int64"))))
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter(datasets = listOf("Train")))
        assertTrue(snap.schemas.isEmpty())
    }

    @Test
    fun `localSnapshot schemas majority wins over a minority of divergent agents`() {
        // Two honest agents agree; one rogue reports a different schema for the same key — majority wins.
        val a1 = makeAgent(population = "us/east", datasets = listOf(DatasetDescriptor("Train", "v1", mapOf("x" to "float32"))))
        val a2 = makeAgent(population = "eu/west", datasets = listOf(DatasetDescriptor("Train", "v1", mapOf("x" to "float32"))))
        val rogue = makeAgent(population = "ap/south", datasets = listOf(DatasetDescriptor("Train", "v1", mapOf("x" to "int32"))))
        val snap = FleetAggregator.localSnapshot(listOf(a1, a2, rogue), FleetFilter(datasets = listOf("Train")))
        assertEquals(1, snap.schemas.size)
        assertEquals(mapOf("x" to "float32"), snap.schemas["Train:v1"])
    }

    @Test
    fun `localSnapshot schemas tie is broken deterministically`() {
        val a1 = makeAgent(population = "us/east", datasets = listOf(DatasetDescriptor("Train", "v1", mapOf("x" to "float32"))))
        val a2 = makeAgent(population = "eu/west", datasets = listOf(DatasetDescriptor("Train", "v1", mapOf("x" to "int32"))))
        val snap = FleetAggregator.localSnapshot(listOf(a1, a2), FleetFilter(datasets = listOf("Train")))
        // 1-1 tie resolved deterministically by sorted-entry text ("x=float32" < "x=int32").
        assertEquals(mapOf("x" to "float32"), snap.schemas["Train:v1"])
    }

    // ---- truncated descriptors --------------------------------------------

    @Test
    fun `a truncated descriptor is counted and flagged but never described`() {
        val agent = makeAgent(datasets = listOf(DatasetDescriptor("Wide", "v1", emptyMap(), truncated = true)))
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter(describeAll = true))
        assertEquals(1, snap.byDataset["Wide:v1"])
        assertEquals(setOf("Wide:v1"), snap.truncatedDatasets)
        assertTrue(snap.schemas.isEmpty(), "a truncated descriptor carries no schema to report")
    }

    @Test
    fun `a truncated descriptor cannot outvote agents that did describe the dataset`() {
        val described = mapOf("x" to "float32")
        val a1 = makeAgent(population = "us/east", datasets = listOf(DatasetDescriptor("Train", "v1", described)))
        val blind = makeAgent(
            population = "eu/west",
            datasets = listOf(DatasetDescriptor("Train", "v1", emptyMap(), truncated = true)),
        )
        val other = makeAgent(
            population = "ap/south",
            datasets = listOf(DatasetDescriptor("Train", "v1", emptyMap(), truncated = true)),
        )
        val snap = FleetAggregator.localSnapshot(listOf(a1, blind, other), FleetFilter(datasets = listOf("Train")))
        assertEquals(described, snap.schemas["Train:v1"], "an empty field map must not win the schema ballot")
        assertEquals(setOf("Train:v1"), snap.truncatedDatasets)
    }

    @Test
    fun `a dataset every agent described is not flagged as truncated`() {
        val agent = makeAgent(datasets = listOf(DatasetDescriptor("Train", "v1", mapOf("x" to "float32"))))
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter(describeAll = true))
        assertTrue(snap.truncatedDatasets.isEmpty())
    }

    @Test
    fun `a truncated dataset is flagged even without a selector or describeAll`() {
        val agent = makeAgent(datasets = listOf(DatasetDescriptor("Wide", "v1", emptyMap(), truncated = true)))
        val snap = FleetAggregator.localSnapshot(listOf(agent), FleetFilter())
        assertEquals(setOf("Wide:v1"), snap.truncatedDatasets)
    }

    @Test
    fun `merge unions truncated keys across replicas`() {
        val p1 = snap(byDataset = mapOf("A:v1" to 1), truncatedDatasets = setOf("A:v1"))
        val p2 = snap(byDataset = mapOf("B:v1" to 1), truncatedDatasets = setOf("B:v1"))
        val merged = FleetAggregator.merge(listOf(p1, p2), replicasTotal = 2)
        assertEquals(setOf("A:v1", "B:v1"), merged.truncatedDatasets)
    }

    @Test
    fun `merge drops a truncated key that the byDataset cap removed`() {
        val overflow = (1..MAX_DATASET_KEYS + 5).associate { "D$it:v1" to 1 }
        val merged = FleetAggregator.merge(
            listOf(snap(byDataset = overflow, truncatedDatasets = overflow.keys)),
            replicasTotal = 1,
        )
        assertEquals(MAX_DATASET_KEYS, merged.byDataset.size)
        assertEquals(merged.byDataset.keys, merged.truncatedDatasets, "a flag without a row would be unreadable")
    }

    // ---- merge: byDataset and schemas -------------------------------------

    @Test
    fun `merge sums byDataset key-wise across parts`() {
        val p1 = snap(byDataset = mapOf("Train:v1" to 2, "Val:v1" to 1))
        val p2 = snap(byDataset = mapOf("Train:v1" to 3))
        val merged = FleetAggregator.merge(listOf(p1, p2), replicasTotal = 2)
        assertEquals(5, merged.byDataset["Train:v1"])
        assertEquals(1, merged.byDataset["Val:v1"])
    }

    @Test
    fun `merge schemas takes the schema from the replica with the most agents for the key`() {
        val honest = mapOf("x" to "float32")
        val rogue = mapOf("x" to "int32")
        // Two sparse rogue replicas (1 agent each) must NOT outvote the replica holding the honest majority.
        val r1 = snap(schemas = mapOf("Train:v1" to rogue), byDataset = mapOf("Train:v1" to 1))
        val r2 = snap(schemas = mapOf("Train:v1" to rogue), byDataset = mapOf("Train:v1" to 1))
        val big = snap(schemas = mapOf("Train:v1" to honest), byDataset = mapOf("Train:v1" to 1000))
        val merged = FleetAggregator.merge(listOf(r1, r2, big), replicasTotal = 3)
        assertEquals(honest, merged.schemas["Train:v1"])
    }

    @Test
    fun `merge mergeSchemas unions disjoint keys from different parts`() {
        val p1 = snap(schemas = mapOf("Train:v1" to mapOf("x" to "float32")))
        val p2 = snap(schemas = mapOf("Train:v2" to mapOf("x" to "int32")))
        val merged = FleetAggregator.merge(listOf(p1, p2), replicasTotal = 2)
        assertEquals(2, merged.schemas.size)
        assertEquals(mapOf("x" to "float32"), merged.schemas["Train:v1"])
        assertEquals(mapOf("x" to "int32"), merged.schemas["Train:v2"])
    }

    @Test
    fun `merge with empty byDataset returns empty byDataset`() {
        val merged = FleetAggregator.merge(emptyList(), replicasTotal = 1)
        assertTrue(merged.byDataset.isEmpty())
    }

    @Test
    fun `merge with empty schemas returns empty schemas`() {
        val merged = FleetAggregator.merge(emptyList(), replicasTotal = 1)
        assertTrue(merged.schemas.isEmpty())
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
        byDataset: Map<String, Int> = emptyMap(),
        schemas: Map<String, Map<String, String>> = emptyMap(),
        truncatedDatasets: Set<String> = emptySet(),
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
        byDataset = byDataset,
        schemas = schemas,
        truncatedDatasets = truncatedDatasets,
    )
}
