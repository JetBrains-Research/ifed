// The settings file is the entry point of every Gradle build.
// Its primary purpose is to define the subprojects.
// It is also used for some aspects of project-wide configuration, like managing plugins, dependencies, etc.
// https://docs.gradle.org/current/userguide/settings_file_basics.html

dependencyResolutionManagement {
    // Use Maven Central as the default repository (where Gradle will download dependencies) in all subprojects.
    @Suppress("UnstableApiUsage")
    repositories {
        mavenCentral()
        maven {
            url = uri("https://packages.jetbrains.team/maven/p/fed/maven")
        }
    }
}

plugins {
    // Use the Foojay Toolchains plugin to automatically download JDKs required by subprojects.
    id("org.gradle.toolchains.foojay-resolver-convention") version "0.8.0"
}

rootProject.name = "ifed"
include("aggregator")
include("aggregator:api")
include("aggregator:service")
include("artifactStorage")
include("artifactStorage:factory")
include("artifactStorage:gcp")
include("artifactStorage:api")
include("artifactStorage:gcp:client")
include("artifactStorage:gcp:server")
include("artifactStorage:gcp:init")
include("testenv")
include("temporal")
include("temporal:server")
include("temporal:database")
include("driver")
include("driver:service")
include("driver:api")
include("driver:core")
include("engine")
include("engine:api")
include("engine:json")
include("engine:tff")
include("assigner")
include("assigner:api")
include("assigner:core")
include("aggregator:core")
include("common:worker")
include("common:std")
include("common:server")
include("assigner:service")
include("common:temporal")