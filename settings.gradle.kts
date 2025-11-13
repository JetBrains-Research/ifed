dependencyResolutionManagement {
  @Suppress("UnstableApiUsage")
  repositories {
    mavenCentral()
    maven {
      url = uri("https://packages.jetbrains.team/maven/p/fed/maven")
    }
  }
}

plugins {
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
include("agent")
include("agent:hive")
include("agent:core")

include("driver:client")