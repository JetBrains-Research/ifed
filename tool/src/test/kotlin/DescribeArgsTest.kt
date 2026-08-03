package org.jetbrains.ifed.tool

import org.junit.jupiter.api.Test
import kotlin.test.assertContentEquals

// `--describe` takes an optional value; kotlinx-cli cannot express that, so the default is
// injected into the argument list before parsing.
class DescribeArgsTest {

  @Test
  fun `bare describe gains the default format`() {
    assertContentEquals(
      arrayOf("browse", "--describe", "plain"),
      withDescribeDefault(arrayOf("browse", "--describe")),
    )
  }

  @Test
  fun `bare describe followed by another flag gains the default`() {
    assertContentEquals(
      arrayOf("browse", "--describe", "plain", "--dataset", "Iris"),
      withDescribeDefault(arrayOf("browse", "--describe", "--dataset", "Iris")),
    )
  }

  @Test
  fun `an explicit format is left alone`() {
    assertContentEquals(
      arrayOf("browse", "--describe", "kotlin"),
      withDescribeDefault(arrayOf("browse", "--describe", "kotlin")),
    )
  }

  @Test
  fun `equals form is left alone`() {
    assertContentEquals(
      arrayOf("browse", "--describe=kotlin"),
      withDescribeDefault(arrayOf("browse", "--describe=kotlin")),
    )
  }

  @Test
  fun `other commands are untouched`() {
    // `task run --describe` is not a thing; only browse gets the rewrite.
    assertContentEquals(
      arrayOf("task", "run", ".", "--describe"),
      withDescribeDefault(arrayOf("task", "run", ".", "--describe")),
    )
  }

  @Test
  fun `a dataset value that looks like a flag is not mistaken for the format`() {
    assertContentEquals(
      arrayOf("browse", "--dataset", "Iris", "--describe", "plain"),
      withDescribeDefault(arrayOf("browse", "--dataset", "Iris", "--describe")),
    )
  }
}
