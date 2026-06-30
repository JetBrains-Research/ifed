package org.jetbrains.ifed.tool

import org.jetbrains.ifed.assigner.api.http.FleetFilter
import org.jetbrains.ifed.assigner.api.http.FleetSnapshot
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.assertThrows

class FleetBrowseRenderTest {

    private fun sampleSnapshot() = FleetSnapshot(
        totalAvailable = 5,
        replicasReached = 3,
        replicasTotal = 3,
        byPopulation = mapOf("us/east" to 3, "eu/west" to 2),
        byVersion = mapOf("1.4.0" to 5),
        byEngine = mapOf("kotlin" to 4, "pytorch:9f3a1c" to 2),
        byRuntimeVersion = mapOf("2.1.0" to 5),
        byGpu = mapOf("yes" to 2, "no" to 3),
        byOs = mapOf("linux" to 4, "darwin" to 1),
        byDataset = emptyMap(),
        schemas = emptyMap(),
    )

    // ---- header line ------------------------------------------------------

    @Test
    fun `rendered output shows total available count in TOTAL row`() {
        val lines = renderFleet(FleetFilter(), sampleSnapshot())
        val total = lines.first { it.contains("total") }
        assertContains(total, "5")
    }

    @Test
    fun `table rows are all the same width`() {
        val lines = renderFleet(FleetFilter(), sampleSnapshot())
        val widths = lines.map { it.length }.toSet()
        assertEquals(1, widths.size, "table not rectangular; widths=$widths lines=$lines")
    }

    // ---- breakdown sections -----------------------------------------------

    @Test
    fun `rendered lines include population bucket keys`() {
        val all = renderFleet(FleetFilter(), sampleSnapshot()).joinToString("\n")
        assertContains(all, "us/east")
        assertContains(all, "eu/west")
    }

    @Test
    fun `rendered lines include version bucket key`() {
        val all = renderFleet(FleetFilter(), sampleSnapshot()).joinToString("\n")
        assertContains(all, "1.4.0")
    }

    @Test
    fun `rendered lines include engine bucket keys including pytorch bridge`() {
        val all = renderFleet(FleetFilter(), sampleSnapshot()).joinToString("\n")
        assertContains(all, "kotlin")
        assertContains(all, "pytorch:9f3a1c")
    }

    @Test
    fun `rendered lines include gpu dimension with yes and no bucket keys`() {
        val all = renderFleet(FleetFilter(), sampleSnapshot()).joinToString("\n")
        assertContains(all, "gpu")
        assertContains(all, "yes")
        assertContains(all, "no")
    }

    @Test
    fun `rendered lines include os bucket keys`() {
        val all = renderFleet(FleetFilter(), sampleSnapshot()).joinToString("\n")
        assertContains(all, "linux")
        assertContains(all, "darwin")
    }

    // ---- filter summary ---------------------------------------------------

    @Test
    fun `rendered header includes population filter when set`() {
        val filter = FleetFilter(population = "us/east")
        val header = renderFleet(filter, sampleSnapshot()).first()
        assertContains(header, "population=us/east")
    }

    @Test
    fun `rendered header includes version filter when set`() {
        val filter = FleetFilter(version = "1.4.*")
        val header = renderFleet(filter, sampleSnapshot()).first()
        assertContains(header, "version=1.4.*")
    }

    @Test
    fun `rendered header includes engine filter when set`() {
        val filter = FleetFilter(engine = ExecutionEngineType.PYTORCH)
        val header = renderFleet(filter, sampleSnapshot()).first()
        assertContains(header, "engine=pytorch")
    }

    @Test
    fun `rendered header includes gpu filter when set`() {
        val filter = FleetFilter(gpu = true)
        val header = renderFleet(filter, sampleSnapshot()).first()
        assertContains(header, "gpu=true")
    }

    @Test
    fun `rendered header includes os filter when set`() {
        val filter = FleetFilter(os = "linux")
        val header = renderFleet(filter, sampleSnapshot()).first()
        assertContains(header, "os=linux")
    }

    @Test
    fun `rendered header includes arch filter when set`() {
        val filter = FleetFilter(arch = "x86_64")
        val header = renderFleet(filter, sampleSnapshot()).first()
        assertContains(header, "arch=x86_64")
    }

    @Test
    fun `rendered header has no filter summary when all filters null`() {
        val header = renderFleet(FleetFilter(), sampleSnapshot()).first()
        assertFalse(header.contains("population="), "Unexpected filter summary: $header")
        assertFalse(header.contains("version="), "Unexpected filter summary: $header")
    }

    // ---- empty snapshot ---------------------------------------------------

    @Test
    fun `rendering empty snapshot does not throw`() {
        val empty = FleetSnapshot(
            totalAvailable = 0,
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
        val lines = renderFleet(FleetFilter(), empty)
        assertTrue(lines.isNotEmpty())
    }

    @Test
    fun `rendering empty snapshot shows zero in TOTAL row`() {
        val empty = FleetSnapshot(
            totalAvailable = 0,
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
        val total = renderFleet(FleetFilter(), empty).first { it.contains("total") }
        assertContains(total, "0")
    }

    @Test
    fun `rendering empty snapshot produces no breakdown section lines`() {
        val empty = FleetSnapshot(
            totalAvailable = 0,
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
        val all = renderFleet(FleetFilter(), empty).joinToString("\n")
        val titles = listOf("population", "version", "engine", "gpu", "os")
        assertTrue(titles.none { all.contains(it) }, "Expected no section names for empty snapshot, got:\n$all")
    }

    // ---- heading style + replica warning ----------------------------------

    @Test
    fun `heading is bold when bold styling provided`() {
        val lines = renderFleet(FleetFilter(), sampleSnapshot()) { "<b>$it</b>" }
        val heading = lines.first { it.contains("Value") }
        assertContains(heading, "<b>Value")
    }

    @Test
    fun `dimension labels are bold when bold styling provided`() {
        val lines = renderFleet(FleetFilter(), sampleSnapshot()) { "<b>$it</b>" }
        assertContains(lines.first { it.contains("population") }, "<b>population")
        assertContains(lines.first { it.contains("total") }, "<b>total")
    }

    @Test
    fun `warns when not all replicas reached`() {
        val snap = sampleSnapshot().copy(replicasReached = 1, replicasTotal = 3)
        val all = renderFleet(FleetFilter(), snap).joinToString("\n")
        assertContains(all, "warning")
        assertContains(all, "1/3")
    }

    @Test
    fun `no warning when all replicas reached`() {
        val all = renderFleet(FleetFilter(), sampleSnapshot()).joinToString("\n")
        assertFalse(all.contains("warning"), "unexpected warning: $all")
    }

    // ---- runtime-version section and engine bridge rendering ---------------

    @Test
    fun `rendered lines include runtime-version bucket keys`() {
        val all = renderFleet(FleetFilter(), sampleSnapshot()).joinToString("\n")
        assertContains(all, "runtime-version")
        assertContains(all, "2.1.0")
    }

    @Test
    fun `rendered header folds bridge ids into the engine filter`() {
        val filter = FleetFilter(engine = ExecutionEngineType.PYTORCH, engineVersion = listOf("9f3a1c", "aabbcc"))
        val header = renderFleet(filter, sampleSnapshot()).first()
        assertContains(header, "engine=pytorch:9f3a1c,pytorch:aabbcc")
    }

    @Test
    fun `rendered header includes runtime-version filter when set`() {
        val filter = FleetFilter(runtimeVersion = "2.*")
        val header = renderFleet(filter, sampleSnapshot()).first()
        assertContains(header, "runtime-version=2.*")
    }

    @Test
    fun `engine section shows pytorch bridge key and no separate engine-version dimension`() {
        val snap = FleetSnapshot(
            totalAvailable = 6,
            replicasReached = 1,
            replicasTotal = 1,
            byPopulation = emptyMap(),
            byVersion = emptyMap(),
            byEngine = mapOf("kotlin" to 4, "pytorch:9f3a1c" to 2),
            byRuntimeVersion = emptyMap(),
            byGpu = emptyMap(),
            byOs = emptyMap(),
            byDataset = emptyMap(),
            schemas = emptyMap(),
        )
        val all = renderFleet(FleetFilter(), snap).joinToString("\n")
        assertContains(all, "pytorch:9f3a1c")
        assertFalse(all.contains("engine-version"), "no standalone engine-version dimension should appear")
    }

    @Test
    fun `runtime-version section absent when byRuntimeVersion is empty`() {
        val snap = sampleSnapshot().copy(byRuntimeVersion = emptyMap())
        val all = renderFleet(FleetFilter(), snap).joinToString("\n")
        assertFalse(all.contains("runtime-version"), "runtime-version section should be absent for empty map")
    }

    // ---- Datasets table ---------------------------------------------------

    private fun snapWithDatasets(
        byDataset: Map<String, Int>,
    ) = sampleSnapshot().copy(byDataset = byDataset)

    @Test
    fun `renderFleet includes Datasets table when byDataset is non-empty`() {
        val snap = snapWithDatasets(mapOf("Iris:v1" to 3))
        val all = renderFleet(FleetFilter(), snap).joinToString("\n")
        assertContains(all, "Iris")
        assertContains(all, "v1")
        assertContains(all, "3")
    }

    @Test
    fun `renderFleet omits Datasets table when byDataset is empty`() {
        val snap = sampleSnapshot()
        val all = renderFleet(FleetFilter(), snap).joinToString("\n")
        assertFalse(all.contains("Datasets"), "Datasets section should be omitted when empty")
    }

    @Test
    fun `renderFleet Datasets table shows dataset name in Name column`() {
        val snap = snapWithDatasets(mapOf("MySet:abc123" to 2))
        val all = renderFleet(FleetFilter(), snap).joinToString("\n")
        assertContains(all, "MySet")
        assertContains(all, "abc123")
    }

    @Test
    fun `renderFleet Datasets table orders by count descending then key ascending`() {
        val snap = snapWithDatasets(mapOf("Alpha:v1" to 1, "Beta:v1" to 5, "Gamma:v1" to 5))
        val lines = renderFleet(FleetFilter(), snap)
        val dataLines = lines.filter { it.contains("v1") && !it.contains("version") }
        val betaIdx = dataLines.indexOfFirst { it.contains("Beta") }
        val gammaIdx = dataLines.indexOfFirst { it.contains("Gamma") }
        val alphaIdx = dataLines.indexOfFirst { it.contains("Alpha") }
        // Both Beta and Gamma have count 5, Alpha has 1 — Alpha must appear after both
        assertTrue(alphaIdx > betaIdx, "Alpha (count=1) should appear after Beta (count=5)")
        assertTrue(alphaIdx > gammaIdx, "Alpha (count=1) should appear after Gamma (count=5)")
        // Beta and Gamma both have count 5, Beta < Gamma lexicographically
        assertTrue(betaIdx < gammaIdx, "Beta should appear before Gamma (same count, lex order)")
    }

    @Test
    fun `renderFleet does not crash when byDataset is empty`() {
        val snap = sampleSnapshot()
        val lines = renderFleet(FleetFilter(), snap)
        assertTrue(lines.isNotEmpty())
    }

    // ---- renderDescribe ---------------------------------------------------

    private fun snapWithSchemas(
        schemas: Map<String, Map<String, String>>,
        byDataset: Map<String, Int> = emptyMap(),
    ) = sampleSnapshot().copy(schemas = schemas, byDataset = byDataset)

    @Test
    fun `renderDescribe shows field names in rows`() {
        val snap = snapWithSchemas(mapOf("Iris:v1" to mapOf("sepal_length" to "float32", "species" to "int32")))
        val all = renderDescribe("Iris", FleetFilter(), snap).joinToString("\n")
        assertContains(all, "sepal_length")
        assertContains(all, "species")
    }

    @Test
    fun `renderDescribe type column shows describe form not raw canonical`() {
        val snap = snapWithSchemas(mapOf("Iris:v1" to mapOf("x" to "float32")))
        val all = renderDescribe("Iris", FleetFilter(), snap).joinToString("\n")
        assertContains(all, "Float(32)")
    }

    @Test
    fun `renderDescribe Versions column lists version membership`() {
        val snap = snapWithSchemas(
            mapOf(
                "Train:v1" to mapOf("x" to "float32"),
                "Train:v2" to mapOf("x" to "float32"),
            )
        )
        val all = renderDescribe("Train", FleetFilter(), snap).joinToString("\n")
        assertContains(all, "v1")
        assertContains(all, "v2")
    }

    @Test
    fun `renderDescribe type-drift across versions produces two rows`() {
        val snap = snapWithSchemas(
            mapOf(
                "Train:v1" to mapOf("x" to "float32"),
                "Train:v2" to mapOf("x" to "int32"),
            )
        )
        val lines = renderDescribe("Train", FleetFilter(), snap)
        val xRows = lines.filter { it.contains("│") && it.contains("x") }
        assertEquals(2, xRows.size, "type-drift on field x should produce two separate rows")
    }

    @Test
    fun `renderDescribe pinned version only includes that version schema`() {
        val snap = snapWithSchemas(
            mapOf(
                "Train:v1" to mapOf("x" to "float32"),
                "Train:v2" to mapOf("zeta" to "int64"),
            )
        )
        val all = renderDescribe("Train:v1", FleetFilter(), snap).joinToString("\n")
        assertContains(all, "x")
        assertFalse(all.contains("zeta"), "pinned to v1 should not show v2 field zeta")
    }

    @Test
    fun `renderDescribe zero-match throws with filter-aware error`() {
        val snap = snapWithSchemas(emptyMap())
        val ex = assertThrows<IllegalStateException> {
            renderDescribe("Train", FleetFilter(), snap)
        }
        assertContains(ex.message ?: "", "Train")
    }

    @Test
    fun `renderDescribe corner cell uses dataset name`() {
        val snap = snapWithSchemas(mapOf("Iris:v1" to mapOf("x" to "float32")))
        val lines = renderDescribe("Iris", FleetFilter(), snap)
        // Corner cell (header row) must contain the dataset name
        val headerRow = lines.drop(1).first { it.contains("│") }
        assertContains(headerRow, "Iris")
    }

    // ---- renderSnippet pytorch -----------------------------------------------

    @Test
    fun `renderSnippet pytorch scalar int32 renders Integer with bits=32`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("label" to "int32")))
        val out = renderSnippet("MyData:v1", snap, SnippetTarget.PYTORCH).joinToString("\n")
        assertContains(out, "Integer(bits=32)")
    }

    @Test
    fun `renderSnippet pytorch scalar float32 renders Float with bits=32`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("x" to "float32")))
        val out = renderSnippet("MyData:v1", snap, SnippetTarget.PYTORCH).joinToString("\n")
        assertContains(out, "Float(bits=32)")
    }

    @Test
    fun `renderSnippet pytorch bool renders Boolean without bits`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("flag" to "bool")))
        val out = renderSnippet("MyData:v1", snap, SnippetTarget.PYTORCH).joinToString("\n")
        assertContains(out, "Boolean()")
        assertFalse(out.contains("bits="), "Boolean should have no bits=")
    }

    @Test
    fun `renderSnippet pytorch string renders String without bits`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("text" to "string")))
        val out = renderSnippet("MyData:v1", snap, SnippetTarget.PYTORCH).joinToString("\n")
        assertContains(out, "String()")
        assertFalse(out.contains("bits="), "String should have no bits=")
    }

    @Test
    fun `renderSnippet pytorch tensor float32 3x32x32 renders positional shape plus bits`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("img" to "float32[3,32,32]")))
        val out = renderSnippet("MyData:v1", snap, SnippetTarget.PYTORCH).joinToString("\n")
        assertContains(out, "Float(3, 32, 32, bits=32)")
    }

    @Test
    fun `renderSnippet pytorch int8 renders Integer bits=8`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("b" to "int8")))
        val out = renderSnippet("MyData:v1", snap, SnippetTarget.PYTORCH).joinToString("\n")
        assertContains(out, "Integer(bits=8)")
    }

    @Test
    fun `renderSnippet pytorch int64 renders Integer bits=64 for categorical`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("cat" to "int64")))
        val out = renderSnippet("MyData:v1", snap, SnippetTarget.PYTORCH).joinToString("\n")
        assertContains(out, "Integer(bits=64)")
    }

    @Test
    fun `renderSnippet pytorch float16 renders Float bits=16`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("h" to "float16")))
        val out = renderSnippet("MyData:v1", snap, SnippetTarget.PYTORCH).joinToString("\n")
        assertContains(out, "Float(bits=16)")
    }

    @Test
    fun `renderSnippet pytorch bfloat16 renders comment placeholder not Float bits=16`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("bf" to "bfloat16")))
        val out = renderSnippet("MyData:v1", snap, SnippetTarget.PYTORCH).joinToString("\n")
        assertContains(out, "# bf: bfloat16 has no PyTorch SDK descriptor")
        assertFalse(out.contains("Float(bits=16)"), "bfloat16 must not collapse to Float(bits=16)")
    }

    @Test
    fun `renderSnippet pytorch uint8 renders Integer bits=8`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("u" to "uint8")))
        val out = renderSnippet("MyData:v1", snap, SnippetTarget.PYTORCH).joinToString("\n")
        assertContains(out, "Integer(bits=8)")
    }

    @Test
    fun `renderSnippet pytorch class header uses dataset name`() {
        val snap = snapWithSchemas(mapOf("Iris:v1" to mapOf("x" to "float32")))
        val out = renderSnippet("Iris:v1", snap, SnippetTarget.PYTORCH).joinToString("\n")
        assertContains(out, "class Iris(ifed.Dataset):")
    }

    @Test
    fun `renderSnippet pytorch zero match throws`() {
        val snap = snapWithSchemas(emptyMap())
        assertThrows<IllegalStateException> { renderSnippet("Missing:v1", snap, SnippetTarget.PYTORCH) }
    }

    @Test
    fun `renderSnippet pytorch multiple versions without pin throws`() {
        val snap = snapWithSchemas(
            mapOf(
                "Train:v1" to mapOf("x" to "float32"),
                "Train:v2" to mapOf("x" to "float32"),
            )
        )
        assertThrows<IllegalArgumentException> { renderSnippet("Train", snap, SnippetTarget.PYTORCH) }
    }

    // ---- renderSnippet kotlin ------------------------------------------------

    @Test
    fun `renderSnippet kotlin int8 maps to Byte`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("b" to "int8")))
        val out = renderSnippet("MyData:v1", snap, SnippetTarget.KOTLIN).joinToString("\n")
        assertContains(out, "Byte")
    }

    @Test
    fun `renderSnippet kotlin int16 maps to Short`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("s" to "int16")))
        val out = renderSnippet("MyData:v1", snap, SnippetTarget.KOTLIN).joinToString("\n")
        assertContains(out, "Short")
    }

    @Test
    fun `renderSnippet kotlin int32 maps to Int`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("i" to "int32")))
        val out = renderSnippet("MyData:v1", snap, SnippetTarget.KOTLIN).joinToString("\n")
        assertContains(out, ": Int,")
    }

    @Test
    fun `renderSnippet kotlin int64 maps to Long`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("l" to "int64")))
        val out = renderSnippet("MyData:v1", snap, SnippetTarget.KOTLIN).joinToString("\n")
        assertContains(out, "Long")
    }

    @Test
    fun `renderSnippet kotlin float32 maps to Float`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("f" to "float32")))
        val out = renderSnippet("MyData:v1", snap, SnippetTarget.KOTLIN).joinToString("\n")
        assertContains(out, ": Float,")
    }

    @Test
    fun `renderSnippet kotlin float64 maps to Double`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("d" to "float64")))
        val out = renderSnippet("MyData:v1", snap, SnippetTarget.KOTLIN).joinToString("\n")
        assertContains(out, "Double")
    }

    @Test
    fun `renderSnippet kotlin float16 maps to Float`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("h" to "float16")))
        val out = renderSnippet("MyData:v1", snap, SnippetTarget.KOTLIN).joinToString("\n")
        assertContains(out, ": Float,")
    }

    @Test
    fun `renderSnippet kotlin bfloat16 maps to Float`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("bf" to "bfloat16")))
        val out = renderSnippet("MyData:v1", snap, SnippetTarget.KOTLIN).joinToString("\n")
        assertContains(out, ": Float,")
    }

    @Test
    fun `renderSnippet kotlin bool maps to Boolean`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("flag" to "bool")))
        val out = renderSnippet("MyData:v1", snap, SnippetTarget.KOTLIN).joinToString("\n")
        assertContains(out, "Boolean")
    }

    @Test
    fun `renderSnippet kotlin string maps to String`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("text" to "string")))
        val out = renderSnippet("MyData:v1", snap, SnippetTarget.KOTLIN).joinToString("\n")
        assertContains(out, ": String,")
    }

    @Test
    fun `renderSnippet kotlin float tensor maps to List Float`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("img" to "float32[3,32,32]")))
        val out = renderSnippet("MyData:v1", snap, SnippetTarget.KOTLIN).joinToString("\n")
        assertContains(out, "List<Float>")
    }

    @Test
    fun `renderSnippet kotlin int tensor maps to List Int`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("ids" to "int32[10]")))
        val out = renderSnippet("MyData:v1", snap, SnippetTarget.KOTLIN).joinToString("\n")
        assertContains(out, "List<Int>")
    }

    @Test
    fun `renderSnippet kotlin class header uses data class Name Record form`() {
        val snap = snapWithSchemas(mapOf("Iris:v1" to mapOf("x" to "float32")))
        val out = renderSnippet("Iris:v1", snap, SnippetTarget.KOTLIN).joinToString("\n")
        assertContains(out, "data class IrisRecord(")
    }

    @Test
    fun `renderSnippet kotlin uint8 maps to Int`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("u" to "uint8")))
        val out = renderSnippet("MyData:v1", snap, SnippetTarget.KOTLIN).joinToString("\n")
        assertContains(out, ": Int,")
    }

    // ---- snippet rejects unsafe field/dataset names -----------------------

    @Test
    fun `renderSnippet pytorch rejects field name containing a space`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("bad name" to "int32")))
        assertThrows<IllegalArgumentException> { renderSnippet("MyData:v1", snap, SnippetTarget.PYTORCH) }
    }

    @Test
    fun `renderSnippet pytorch rejects field name containing an equals sign`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("x = __import__('os')" to "int32")))
        assertThrows<IllegalArgumentException> { renderSnippet("MyData:v1", snap, SnippetTarget.PYTORCH) }
    }

    @Test
    fun `renderSnippet kotlin rejects field name containing a newline`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("x\nval y" to "int32")))
        assertThrows<IllegalArgumentException> { renderSnippet("MyData:v1", snap, SnippetTarget.KOTLIN) }
    }

    @Test
    fun `renderSnippet kotlin rejects field name with a dot`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("a.b" to "int32")))
        assertThrows<IllegalArgumentException> { renderSnippet("MyData:v1", snap, SnippetTarget.KOTLIN) }
    }

    @Test
    fun `renderSnippet pytorch unrecognized type value renders placeholder not raw string`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("feature" to "__import__('os').system")))
        val out = renderSnippet("MyData:v1", snap, SnippetTarget.PYTORCH).joinToString("\n")
        assertFalse(out.contains("__import__"), "raw type value must never reach the snippet source")
        assertContains(out, "# feature:")
    }

    @Test
    fun `renderSnippet kotlin unrecognized type value renders comment not raw string`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("feature" to "__import__('os').system")))
        val out = renderSnippet("MyData:v1", snap, SnippetTarget.KOTLIN).joinToString("\n")
        assertFalse(out.contains("__import__"), "raw type value must never reach the snippet source")
        assertContains(out, "// feature:")
    }

    // ---- bfloat16 distinct from float16 -------------------------------

    @Test
    fun `renderDescribe bfloat16 shows BFloat16 distinctly`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("bf" to "bfloat16")))
        val all = renderDescribe("MyData", FleetFilter(), snap).joinToString("\n")
        assertContains(all, "BFloat16")
    }

    @Test
    fun `renderDescribe float16 stays Float-16 distinct from bfloat16`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("h" to "float16")))
        val all = renderDescribe("MyData", FleetFilter(), snap).joinToString("\n")
        assertContains(all, "Float(16)")
        assertFalse(all.contains("BFloat16"), "float16 must not render as BFloat16")
    }

    @Test
    fun `renderSnippet kotlin float16 carries lossy flag`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("h" to "float16")))
        val out = renderSnippet("MyData:v1", snap, SnippetTarget.KOTLIN).joinToString("\n")
        assertContains(out, "// float16")
    }

    @Test
    fun `renderSnippet kotlin tensor carries flattened flag`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("img" to "float32[3,32,32]")))
        val out = renderSnippet("MyData:v1", snap, SnippetTarget.KOTLIN).joinToString("\n")
        assertContains(out, "// [3,32,32] flattened")
    }

    // ---- flat Datasets and Describe tables (no inter-row rules) --------

    @Test
    fun `renderFleet Datasets table has no inter-row separator between dataset rows`() {
        val snap = snapWithDatasets(mapOf("Alpha:v1" to 3, "Beta:v1" to 2, "Gamma:v1" to 1))
        val lines = renderFleet(FleetFilter(), snap)
        val datasetsStart = lines.indexOfFirst { it.contains("Datasets") }
        val tableLines = lines.drop(datasetsStart)
        // Exactly one mid rule (between the header and the single flat group of rows).
        val midRules = tableLines.count { it.startsWith("├") }
        assertEquals(1, midRules, "Datasets table should be flat: one mid rule, got $midRules in:\n${tableLines.joinToString("\n")}")
    }

    @Test
    fun `renderDescribe table has no inter-row separator between field rows`() {
        val snap = snapWithSchemas(
            mapOf("Iris:v1" to mapOf("a" to "float32", "b" to "int32", "c" to "bool"))
        )
        val lines = renderDescribe("Iris", FleetFilter(), snap)
        val midRules = lines.count { it.startsWith("├") }
        assertEquals(1, midRules, "Describe table should be flat: one mid rule, got $midRules in:\n${lines.joinToString("\n")}")
    }

    // ---- sanitization and malformed dims --------------------------

    @Test
    fun `renderFleet strips control characters from dataset name`() {
        val ctrl = Char(0x1B).toString()
        val snap = snapWithDatasets(mapOf("Ev${ctrl}il:v1" to 1))
        val all = renderFleet(FleetFilter(), snap).joinToString("\n")
        assertFalse(all.contains(ctrl), "ESC must be stripped from rendered cells")
        assertContains(all, "Ev?il")
    }

    @Test
    fun `renderSnippet kotlin tolerates malformed tensor dims without throwing`() {
        val snap = snapWithSchemas(mapOf("MyData:v1" to mapOf("x" to "float32[abc]")))
        // parseCanonical falls back instead of NumberFormatException.
        renderSnippet("MyData:v1", snap, SnippetTarget.KOTLIN)
    }
}
