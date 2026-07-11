package org.jetbrains.ifed.driver.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class MetricsDashboardUrlTest {

  @Test
  fun `trackio backend with project and run yields the dashboard url`() {
    assertEquals(
      "https://huggingface.co/spaces/x/y?project=proj&runs=task-1",
      DriverCore.metricsDashboardUrl("https://huggingface.co/spaces/x/y", "trackio", "proj", "task-1"),
    )
  }

  @Test
  fun `null when the space url is not configured`() {
    assertNull(DriverCore.metricsDashboardUrl(null, "trackio", "proj", "task-1"))
  }

  @Test
  fun `null for a non-trackio backend`() {
    assertNull(DriverCore.metricsDashboardUrl("https://huggingface.co/spaces/x/y", "stdout", "proj", "task-1"))
  }

  @Test
  fun `null when the project is missing`() {
    assertNull(DriverCore.metricsDashboardUrl("https://huggingface.co/spaces/x/y", "trackio", null, "task-1"))
  }

  @Test
  fun `url-encodes the project and run`() {
    assertEquals(
      "https://huggingface.co/spaces/x/y?project=a%2Fb+c&runs=id%2F1",
      DriverCore.metricsDashboardUrl("https://huggingface.co/spaces/x/y", "trackio", "a/b c", "id/1"),
    )
  }
}
