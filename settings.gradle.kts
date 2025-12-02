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
include("agent")
include("agent:core")
include("agent:hive")
include("executor")
include("executor:api")
include("executor:core")
include("executor:server")
include("artifactStorage")
include("artifactStorage:api")
include("artifactStorage:factory")
include("artifactStorage:gcp")
include("artifactStorage:gcp:client")
include("artifactStorage:gcp:server")
include("assigner:api:http")
include("assigner:api:temporal")
include("assigner:core")
include("assigner:server")
include("common:server")
include("common:std")
include("common:temporal")
include("common:worker")
include("driver:api:http")
include("driver:api:temporal")
include("driver:core")
include("driver:server")
include("engine")
include("engine:api")
include("engine:json")
include("engine:tff")
include("temporal")
include("temporal:database")
include("temporal:server")
include("tool")
include("driver:client")
include("common:serialize")

include("assigner:client")
include("population")