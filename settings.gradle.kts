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
include("aggregator:core")
include("aggregator:server")
include("artifactStorage")
include("artifactStorage:api")
include("artifactStorage:factory")
include("artifactStorage:gcp")
include("artifactStorage:gcp:client")
include("artifactStorage:gcp:init")
include("artifactStorage:gcp:server")
include("assigner")
include("assigner:api")
include("assigner:core")
include("assigner:server")
include("common:server")
include("common:std")
include("common:temporal")
include("common:worker")
include("driver")
include("driver:api")
include("driver:core")
include("driver:server")
include("engine")
include("engine:api")
include("engine:json")
include("engine:tff")
include("temporal")
include("temporal:database")
include("temporal:server")
include("testenv")
include("agent")