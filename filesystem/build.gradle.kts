plugins {
    id("buildsrc.convention.kotlin-jvm")
}

group = "org.scobca"

repositories {
    mavenCentral()
}

dependencies {
    implementation(project(":github-client"))

    implementation(libs.jnr.fuse)
    implementation(libs.kotlinxCoroutines)
    implementation(libs.kotlinxSerialization)
    testImplementation(kotlin("test"))
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
}
