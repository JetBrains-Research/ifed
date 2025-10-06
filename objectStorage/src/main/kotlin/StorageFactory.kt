package org.jetbrains.ifed.objectStorage

enum class ObjectStorageType {
    INPLACE,
    /*GCP,
    LOCAL,*/
}

fun createObjectStorage(type: ObjectStorageType): ObjectStorage = when (type) {
    ObjectStorageType.INPLACE -> InplaceStorge()
}