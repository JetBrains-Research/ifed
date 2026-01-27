package org.jetbrains.ifed.artifactStorage.factory

import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec

fun interface StorageProvider<T : ArtifactStorageSpec> {
  fun create(spec: T, mirror: String?): ArtifactStorage
}

object StorageRegistry {
  private val providers = mutableMapOf<Class<out ArtifactStorageSpec>, StorageProvider<*>>()

  fun <T : ArtifactStorageSpec> register(specClass: Class<T>, provider: StorageProvider<T>) {
    providers[specClass] = provider
  }

  @Suppress("UNCHECKED_CAST")
  fun <T : ArtifactStorageSpec> get(spec: T): StorageProvider<T>? =
    providers[spec::class.java] as? StorageProvider<T>
}

fun createArtifactStorage(spec: ArtifactStorageSpec, mirror: String? = null): ArtifactStorage {
  val storage = when (spec) {
    is ArtifactStorageSpec.Gcs -> StorageRegistry.get(spec)?.create(spec, mirror)
      ?: error("GCS storage provider not registered")

    is ArtifactStorageSpec.Fs -> FileStorage(spec)
    is ArtifactStorageSpec.Http -> HttpStorage()
  }

  return ChecksumAwareStorage(storage)
}
