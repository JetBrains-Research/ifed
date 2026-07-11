import buildsrc.registerSurfaceTask

plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(project(":engine:kotlin:common"))
  api(project(":engine:api:server"))
  implementation(libs.bundles.logging)

  testImplementation(kotlin("test"))
  testImplementation(project(":tool"))
  testImplementation(project(":engine:kotlin:agent"))
  testImplementation(testFixtures(project(":engine:kotlin:common")))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
}

registerSurfaceTask()  // `./version` probe: writes this component's surface JSON (shared buildSrc task)
