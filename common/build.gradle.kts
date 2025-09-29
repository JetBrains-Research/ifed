plugins {
    kotlin("jvm")
}

repositories {
    mavenCentral()
}

dependencies {
}

kotlin {
    jvmToolchain(17)
}

tasks.test {
    useJUnitPlatform()
}