import org.jlleitschuh.gradle.ktlint.KtlintExtension

plugins {
    id("org.jlleitschuh.gradle.ktlint") version "14.2.0"
}

ktlint {
    kotlinScriptAdditionalPaths {
        include(
            fileTree("buildSrc") {
                include("*.gradle.kts", "src/**/*.gradle.kts")
            },
        )
    }
}

allprojects {
    apply(plugin = "org.jlleitschuh.gradle.ktlint")

    configure<KtlintExtension> {
        baseline.set(layout.projectDirectory.file("config/ktlint/baseline.xml"))
    }
}
