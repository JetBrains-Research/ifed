package org.jetbrains.ifed.engine.kotlin.wire

import kotlin.test.Test
import kotlin.test.assertTrue

// The fixed kotlin engine envelopes project to a proto descriptor — incl. FederateContext's Map<String,List<String>>
// (kotlinx synthesizes a nested message) — wrapped as the ./version `wire` surface facet.
class WireSurfaceTest {
  @Test
  fun `projects the real envelopes into a wire surface`() {
    val proto = agentServerKotlinWire()
    assertTrue(proto.contains("message InitEngineContext"), "init envelope projected")
    assertTrue(proto.contains("message FederateContext"), "federate envelope projected")
    assertTrue(proto.contains("FederateContext_datasets"), "map<string,list> synthesized to a nested message")

    val surface = wireSurfaceJson()
    assertTrue(surface.contains("\"kind\":\"wire\""), "emitted as a wire facet")
    assertTrue(surface.contains("InitEngineContext"), "proto embedded in the surface")
  }
}
