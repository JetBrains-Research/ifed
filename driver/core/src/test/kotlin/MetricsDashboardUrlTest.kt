package org.jetbrains.ifed.driver.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class MetricsDashboardUrlTest {

  @Test
  fun `trackio backend with project yields the dashboard url`() {
    assertEquals(
      "https://huggingface.co/spaces/x/y?project=proj",
      DriverCore.metricsDashboardUrl("https://huggingface.co/spaces/x/y", "trackio", "proj"),
    )
  }

  @Test
  fun `null when the space url is not configured`() {
    assertNull(DriverCore.metricsDashboardUrl(null, "trackio", "proj"))
  }

  @Test
  fun `null for a non-trackio backend`() {
    assertNull(DriverCore.metricsDashboardUrl("https://huggingface.co/spaces/x/y", "stdout", "proj"))
  }

  @Test
  fun `null when the project is missing`() {
    assertNull(DriverCore.metricsDashboardUrl("https://huggingface.co/spaces/x/y", "trackio", null))
  }

  @Test
  fun `url-encodes the project`() {
    assertEquals(
      "https://huggingface.co/spaces/x/y?project=a%2Fb+c",
      DriverCore.metricsDashboardUrl("https://huggingface.co/spaces/x/y", "trackio", "a/b c"),
    )
  }
}
