plugins {
    id("buildsrc.convention.kotlin-jvm")
}

dependencies {
    api(platform(libs.grpcBom))
    api(project(":artifactStorage:api"))
    api(libs.temporal)
    api(project(":engine:api"))
}
