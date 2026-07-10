import buildsrc.registerSurfaceTask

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
  testImplementation(project(":dataset:chronicleQueue"))
  testImplementation(platform(libs.junitBom))
  testImplementation(libs.junitJupiter)
  testImplementation(libs.kotlinCoroutinesTest)
}

tasks.test {
  jvmArgs(
    "--add-exports=java.base/jdk.internal.ref=ALL-UNNAMED",
    "--add-exports=java.base/sun.nio.ch=ALL-UNNAMED",
    "--add-exports=jdk.unsupported/sun.misc=ALL-UNNAMED",
    "--add-opens=java.base/java.lang=ALL-UNNAMED",
    "--add-opens=java.base/java.lang.reflect=ALL-UNNAMED",
    "--add-opens=java.base/java.io=ALL-UNNAMED",
    "--add-opens=java.base/java.util=ALL-UNNAMED"
  )
}

registerSurfaceTask()  // `./version` probe: writes this component's surface JSON (shared buildSrc task)
