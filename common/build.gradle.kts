plugins {
    kotlin("jvm")
}

repositories {
    mavenCentral()
}

dependencies {
    implementation(libs.bundles.kotlinxEcosystem)
}

kotlin {
    jvmToolchain(17)
}

tasks.test {
    useJUnitPlatform()
}