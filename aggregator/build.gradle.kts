plugins {
    // Apply the shared build logic from a convention plugin.
    // The shared code is located in `buildSrc/src/main/kotlin/kotlin-jvm.gradle.kts`.
    id("buildsrc.convention.kotlin-jvm")

    // Apply the Application plugin to add support for building an executable JVM application.
    application
    alias(libs.plugins.kotlinPluginSerialization)
}

dependencies {
    // Ktor server dependencies
    implementation(libs.bundles.ktorServer)
    implementation(libs.bundles.kotlinxEcosystem)

    // SLF4J provider: use Logback Classic
    implementation(libs.logbackClassic)
}

application {
    // Define the Fully Qualified Name for the application main class
    mainClass = "org.jetbrains.aggregator.AppKt"
}
