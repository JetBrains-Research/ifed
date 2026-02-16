plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(project(":engine:kotlin"))
  api(project(":engine:api:server"))
  implementation(libs.logbackClassic)

  testImplementation(kotlin("test"))
  testImplementation(project(":tool"))
  testImplementation(project(":engine:agent:kotlin"))
  testImplementation(testFixtures(project(":engine:kotlin")))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
}
