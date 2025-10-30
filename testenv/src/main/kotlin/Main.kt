package org.jetbrains.ifed.testenv

import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.map
import org.jetbrains.ifed.artifactStorage.gcp.init.BucketFactory
import org.jetbrains.ifed.common.std.requireEnv

fun scanForBuckets() = System.getenv()
    .filterKeys { it.startsWith("STORAGE_BUCKET_") }
    .values
    .asFlow()
    .map { it.trim() }

suspend fun main() {
    val projectId = requireEnv("PROJECT_ID")
    val storageEmulatorHost = requireEnv("STORAGE_EMULATOR_HOST")
    val buckets = BucketFactory(projectId, storageEmulatorHost)
    scanForBuckets().collect { buckets.create(it) }
}