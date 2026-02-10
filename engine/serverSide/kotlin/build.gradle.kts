plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(project(":engine:kotlin"))
  api(project(":engine:serverSide:api"))
  implementation(libs.logbackClassic)

  testImplementation(kotlin("test"))
  testImplementation(project(":tool"))
  testImplementation(project(":engine:agentSide:kotlin"))
  testImplementation(testFixtures(project(":engine:kotlin")))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
}
