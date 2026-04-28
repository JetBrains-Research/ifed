package org.jetbrains.ifed.tool

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files

/**
 * Tests the slice validation contract enforced by `TaskRunCmd.validateSlice`.
 */
class SliceValidationTest {

    // ---------------------------------------------------------------------------
    // Scenario D boundary: parseTaskSpec reads slice from task.yaml
    // ---------------------------------------------------------------------------

    @Test
    fun `parseTaskSpec reads positive slice field from yaml`() {
        val tmpDir = Files.createTempDirectory("slice-parse-test-").toFile()
        try {
            tmpDir.resolve("task.yaml").writeText(
                """
                datasets:
                  - name: Iris
                    minCount: 10
                    slice: 50
                """.trimIndent()
            )
            val spec = parseTaskSpec(tmpDir.toPath())
            val iris = spec.datasets!!.single()
            assertEquals("Iris", iris.name)
            assertEquals(10, iris.minCount)
            assertEquals(50, iris.slice, "slice should be 50 as specified in YAML")
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `parseTaskSpec maps absent slice field to null`() {
        val tmpDir = Files.createTempDirectory("slice-parse-absent-").toFile()
        try {
            tmpDir.resolve("task.yaml").writeText(
                """
                datasets:
                  - name: Features
                    minCount: 5
                """.trimIndent()
            )
            val spec = parseTaskSpec(tmpDir.toPath())
            assertNull(spec.datasets!!.single().slice,
                "absent slice field should default to null")
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `parseTaskSpec maps explicit null slice to null`() {
        val tmpDir = Files.createTempDirectory("slice-parse-null-").toFile()
        try {
            tmpDir.resolve("task.yaml").writeText(
                """
                datasets:
                  - name: Labels
                    minCount: 1
                    slice: null
                """.trimIndent()
            )
            val spec = parseTaskSpec(tmpDir.toPath())
            assertNull(spec.datasets!!.single().slice,
                "explicit null slice should map to null")
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `parseTaskSpec handles multiple datasets with mixed slice values`() {
        val tmpDir = Files.createTempDirectory("slice-parse-multi-").toFile()
        try {
            tmpDir.resolve("task.yaml").writeText(
                """
                datasets:
                  - name: Features
                    minCount: 1
                    slice: 100
                  - name: Labels
                    minCount: 1
                  - name: Extra
                    minCount: 5
                    slice: 20
                """.trimIndent()
            )
            val spec = parseTaskSpec(tmpDir.toPath())
            val datasets = spec.datasets!!
            assertEquals(3, datasets.size)
            assertEquals(100, datasets.first { it.name == "Features" }.slice)
            assertNull(datasets.first { it.name == "Labels" }.slice)
            assertEquals(20, datasets.first { it.name == "Extra" }.slice)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `parseTaskSpec with empty yaml returns null datasets`() {
        val tmpDir = Files.createTempDirectory("slice-parse-empty-").toFile()
        try {
            tmpDir.resolve("task.yaml").writeText("iterations: 3\n")
            val spec = parseTaskSpec(tmpDir.toPath())
            assertNull(spec.datasets, "datasets should be null when not specified in YAML")
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------------------
    // validateSlice contract — error conditions and boundary
    // ---------------------------------------------------------------------------

    private val physicalFields: Map<String, Map<String, String>> = mapOf(
        "Iris" to mapOf("v" to "float"),
        "Data" to mapOf("v" to "float"),
        "Features" to mapOf("v" to "float"),
    )

    @Test
    fun `validateSlice accepts null slice`() {
        validateSlice(TaskDatasetSpec(name = "Iris", minCount = 5, slice = null), physicalFields)
    }

    @Test
    fun `validateSlice accepts slice equal to minCount`() {
        validateSlice(TaskDatasetSpec(name = "Data", minCount = 3, slice = 3), physicalFields)
    }

    @Test
    fun `validateSlice rejects slice=0 with descriptive message`() {
        val ex = assertThrows<IllegalArgumentException> {
            validateSlice(TaskDatasetSpec(name = "Iris", minCount = 1, slice = 0), physicalFields)
        }
        assert("slice must be positive" in ex.message!!) {
            "Expected 'slice must be positive' in: ${ex.message}"
        }
        assert("Iris" in ex.message!!) {
            "Expected dataset name 'Iris' in: ${ex.message}"
        }
    }

    @Test
    fun `validateSlice rejects negative slice with descriptive message`() {
        val ex = assertThrows<IllegalArgumentException> {
            validateSlice(TaskDatasetSpec(name = "Features", minCount = 1, slice = -1), physicalFields)
        }
        assert("slice must be positive" in ex.message!!) {
            "Expected 'slice must be positive' in: ${ex.message}"
        }
    }

    @Test
    fun `validateSlice rejects slice less than minCount with descriptive message`() {
        val ex = assertThrows<IllegalArgumentException> {
            validateSlice(TaskDatasetSpec(name = "Data", minCount = 5, slice = 2), physicalFields)
        }
        assert("slice must be >= minCount" in ex.message!!) {
            "Expected 'slice must be >= minCount' in: ${ex.message}"
        }
        assert("minCount=5" in ex.message!!) { "Expected 'minCount=5' in: ${ex.message}" }
        assert("slice=2" in ex.message!!) { "Expected 'slice=2' in: ${ex.message}" }
    }
}
