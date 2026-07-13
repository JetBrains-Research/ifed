package org.jetbrains.ifed.versions.wirespike

import kotlin.test.Test
import kotlin.test.assertTrue

// The agent-server-kotlin wire descriptor projects from the REAL fixed envelopes — incl. FederateContext's
// Map<String, List<String>> (kotlinx synthesizes a nested message) and the nullable fields.
class WireContractGenTest {
  @Test
  fun `real envelopes project to a proto descriptor`() {
    val proto = agentServerKotlinWire()
    assertTrue(proto.contains("message InitEngineContext"), "init envelope projected")
    assertTrue(proto.contains("message FederateContext"), "federate envelope projected")
    assertTrue(proto.contains("FederateContext_datasets"), "map<string,list> synthesized to a nested message")
    assertTrue(proto.contains("message DiagnoseResponse"), "referenced types pulled in")
  }
}
