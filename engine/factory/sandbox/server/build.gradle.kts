plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  implementation(project(":engine:api:common"))
  implementation(project(":engine:api:server"))
  implementation(project(":engine:sandbox:api"))
  implementation(project(":engine:sandbox:pool"))
  implementation(project(":engine:sandbox:server:proxy"))

  testImplementation(kotlin("test"))
  testImplementation(libs.kotlinCoroutinesTest)
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(project(":tool"))
  testImplementation(project(":engine:kotlin:common"))
}

tasks.test {
  dependsOn(":engine:sandbox:server:service:shadowJar")
}
