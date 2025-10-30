plugins {
    id("buildsrc.convention.kotlin-jvm")
    application
    alias(libs.plugins.shadowJar)
}

dependencies {
    implementation(libs.bundles.kotlinxEcosystem)
    implementation(libs.logbackClassic)
    implementation(platform(libs.gcloudBom))
    implementation(project(":common:std"))
    implementation(project(":artifactStorage:gcp:init"))
}

val main = "org.jetbrains.ifed.testenv.MainKt"
application {
    mainClass.set(main)
}

tasks.shadowJar {
    archiveClassifier.set("all")
    manifest {
        attributes(mapOf("Main-Class" to main))
    }
}