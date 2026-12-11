plugins {
    id("buildsrc.convention.kotlin-jvm")

    application
}

dependencies {
    implementation(project(":filesystem"))
    implementation(project(":github-client"))
    implementation(libs.kotlinxCoroutines)
    runtimeOnly(libs.logback.classic)
    testImplementation(kotlin("test"))
}

application {
    mainClass = "org.scobca.app.MainKt"
    applicationName = "ghfs"
}

// Resolve the default "mnt" path from the repository root when using :app:run.
tasks.named<JavaExec>("run") {
    workingDir = rootProject.projectDir
}

if (providers.environmentVariable("GHFS_FUSE_TEST").orNull == "1") {
    tasks.test {
        dependsOn(tasks.installDist)
        outputs.upToDateWhen { false }
        outputs.cacheIf { false }
    }
}
