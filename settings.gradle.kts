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
include("agent:api")
include("agent:core")
include("agent:factory")
include("agent:hive")
include("artifactStorage")
include("artifactStorage:api")
include("artifactStorage:factory")
include("artifactStorage:gcp")
include("artifactStorage:gcp:client")
include("artifactStorage:gcp:server")
include("assigner:api:http")
include("assigner:api:temporal")
include("assigner:client")
include("assigner:core")
include("assigner:server")
include("common:serialize")
include("common:server")
include("common:std")
include("common:temporal")
include("common:worker")
include("dataset")
include("dataset:api")
include("dataset:chronicleQueue")
include("driver:api:http")
include("driver:api:temporal")
include("driver:client")
include("driver:core")
include("driver:server")
include("engine")
include("engine:api")
include("engine:kotlin")
include("engine:agentSide:api")
include("engine:agentSide:kotlin")
include("engine:serverSide:api")
include("engine:serverSide:kotlin")
include("engine:serverSide:tff")
include("engine:sandbox:api")
include("engine:sandbox:worker")
include("executor")
include("executor:api")
include("executor:core")
include("executor:server")
include("population")
include("temporal")
include("temporal:database")
include("temporal:server")
include("tool")
