plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(libs.bundles.kotlinxEcosystem)
  implementation(libs.logbackClassic)
  implementation(libs.bundles.ktorClient)
  implementation(libs.apacheCompress)
  implementation(libs.chronicleQueue)
  implementation(project(":assigner:client"))
  implementation(project(":engine:kotlin"))
  implementation(project(":artifactStorage:factory")) // todo: make lighter, agent doesn't need of gcs
  api(project(":dataset:api"))
  api(project(":population"))
}
