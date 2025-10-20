package org.jetbrains.ifed.objectStorage.factory

import org.jetbrains.ifed.objectStorage.api.ObjectStorage
import org.jetbrains.ifed.objectStorage.gcp.client.GcpBucket
import java.nio.file.Path

enum class ObjectStorageType {
    INPLACE,
    GCS,
    FILE,
}

// todo: deprecate in favor to proto
data class StorageContext(
    val type: ObjectStorageType,
    val prefix: String = "",
    val bucketName: String = "",
    val endpoint: String? = null,
    val projectId: String = "",
) {
    init {
        when (type) {
            ObjectStorageType.GCS -> require(bucketName.isNotBlank()) { "Bucket name must not be blank" }
            else -> {}
        }
    }
}

fun createObjectStorage(ctx: StorageContext): ObjectStorage {
    val storage = when (ctx.type) {
        ObjectStorageType.INPLACE -> InplaceStorge()
        ObjectStorageType.GCS -> GcpBucket(
            ctx.projectId,
            ctx.endpoint,
            ctx.bucketName,
            ctx.prefix
        )

        ObjectStorageType.FILE -> FileStorage(Path.of(ctx.prefix))
    }

    return ChecksumAwareStorage(storage)
}