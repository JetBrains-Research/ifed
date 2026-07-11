import buildsrc.registerSurfaceTask

plugins {
  id("buildsrc.convention.kotlin-jvm")
}

// A synthetic module that exercises the `surface` probe against varied Kotlin constructs (see src/main/kotlin)
// plus one re-exposed (`api`) and one bundled (`implementation`) third-party dep. NOT a versioned component
// (absent from versions/registry.json); `versions/test_surface.py` runs `:versions:fixtures:surface` and asserts.
dependencies {
  api("org.slf4j:slf4j-api:2.0.9")                     // re-exposed third-party -> `reexposed` facet
  implementation("com.google.guava:guava:33.0.0-jre")  // bundled third-party -> `assembly` facet
}

registerSurfaceTask()
