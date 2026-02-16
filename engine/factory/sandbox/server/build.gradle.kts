plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(project(":engine:api:common"))
  api(project(":engine:api:server"))
  implementation(project(":engine:sandbox:api"))
  api(project(":engine:sandbox:pool"))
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
