plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(project(":engine:kotlin"))
  api(project(":engine:agentSide:api"))
  implementation(libs.kotlinReflect)

  testImplementation(kotlin("test"))
  testImplementation(project(":tool"))
  testImplementation(testFixtures(project(":engine:kotlin")))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
}
