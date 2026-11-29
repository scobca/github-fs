plugins {
    id("buildsrc.convention.kotlin-jvm")

    application
}

dependencies {
    implementation(project(":filesystem"))
}

application {
    mainClass = "org.scobca.app.MainKt"
}
