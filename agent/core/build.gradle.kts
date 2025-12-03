plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(libs.logbackClassic)
  implementation(libs.bundles.ktorClient)
  implementation(libs.apacheCompress)
  implementation(project(":assigner:client"))
  implementation(project(":artifactStorage:factory")) // todo: make lighter, agent doesn't need of gcs
  implementation(project(":population"))
}
