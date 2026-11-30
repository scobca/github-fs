plugins {
    id("buildsrc.convention.kotlin-jvm")

    application
}

dependencies {
    implementation(project(":filesystem"))
    implementation(project(":github-client"))
}

application {
    mainClass = "org.scobca.app.MainKt"
    applicationName = "ghfs"
}

// Resolve the default "mnt" path from the repository root when using :app:run.
tasks.named<JavaExec>("run") {
    workingDir = rootProject.projectDir
}
