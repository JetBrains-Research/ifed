package org.jetbrains.ifed.objectStorage.factory

import org.jetbrains.ifed.objectStorage.api.ObjectStorage
import org.jetbrains.ifed.objectStorage.gcp.GcpStorage
import java.nio.file.Path

enum class ObjectStorageType {
    INPLACE,
    GCP,
    FILE,
}

data class StorageContext(
    val type: ObjectStorageType,
    val prefix: String = "",
    val bucketName: String = "",
) {
    init {
        when (type) {
            ObjectStorageType.GCP -> require(bucketName.isNotBlank()) { "Bucket name must not be blank" }
            else -> {}
        }
    }
}

fun createObjectStorage(ctx: StorageContext): ObjectStorage = when (ctx.type) {
    ObjectStorageType.INPLACE -> InplaceStorge()
    ObjectStorageType.GCP -> GcpStorage(ctx.bucketName, ctx.prefix)
    ObjectStorageType.FILE -> FileStorage(Path.of(ctx.prefix))
}