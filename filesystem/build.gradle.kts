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
    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinxCoroutines)
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
}
