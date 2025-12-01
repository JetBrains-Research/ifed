plugins {
  id("buildsrc.convention.kotlin-jvm")
}

dependencies {
  api(project(":artifactStorage:api"))
  api(project(":assigner:api:http"))
}
