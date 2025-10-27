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
include("aggregator:engine")
include("aggregator:engine:api")
include("aggregator:engine:json")
include("aggregator:engine:tff")
include("aggregator:service")
include("common")
include("objectStorage")
include("pubsub")
include("pubsub:api")
include("pubsub:gcp")
include("pubsub:gcp:client")
include("pubsub:gcp:init")
include("pubsub:gcp:server")
include("objectStorage:factory")
include("objectStorage:gcp")
include("objectStorage:api")
include("objectStorage:gcp:client")
include("objectStorage:gcp:server")
include("objectStorage:gcp:init")
include("testenv")
include("workflow")
include("workflow:temporal")
include("workflow:temporal:server")
include("workflow:temporal:database")
include("tasker")
include("tasker:service")
include("tasker:api")
include("tasker:temporal")
include("driver")
include("driver:service")
include("driver:api")
include("driver:core")
include("engine")
include("engine:api")