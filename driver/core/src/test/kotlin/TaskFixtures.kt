package org.jetbrains.ifed.driver.core

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.common.types.AssignSeparationPolicy
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.driver.api.http.Computation
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.uploadPrefix
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.VersionRange

// DriverCore.createTask validates the spec: refs must sit under the caller's upload prefix and carry a checksum.
fun ownedRef(name: String, principal: String): ArtifactReference =
    ArtifactReference(path = "${uploadPrefix(principal)}u1/$name", checksum = "cs")

fun federatedTask(principal: String): FederatedTask = FederatedTask(
    population = Population(name = "test/pop", cardinality = 1, version = VersionRange.of("0.0.0")),
    computation = Computation(
        engine = ComputationEngine(),
        serverPlan = ownedRef("plan.pb", principal),
        agentPlan = ownedRef("agent_plan.pb", principal),
        sourceState = ownedRef("src.state", principal),
        policy = ComputationPolicy(emptyList(), AssignSeparationPolicy(0, null, 0), Requirements()),
    ),
    iterationCount = 1,
)
