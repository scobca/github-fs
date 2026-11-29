plugins {
    id("buildsrc.convention.kotlin-jvm")
}

group = "org.scobca"

repositories {
    mavenCentral()
}

dependencies {
    implementation(libs.jnr.fuse)
    testImplementation(kotlin("test"))
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
}
