plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(project(":engine:kotlin:common"))
  api(project(":engine:api:agent"))
  implementation(project(":dataset:api"))
  implementation(project(":dataset:common"))
  implementation(libs.kotlinReflect)

  testImplementation(kotlin("test"))
  testImplementation(project(":tool"))
  testImplementation(testFixtures(project(":engine:kotlin:common")))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
}
