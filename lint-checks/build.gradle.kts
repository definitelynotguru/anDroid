plugins {
    `java-library`
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(17)
}

tasks.jar {
    manifest {
        attributes("Lint-Registry-v2" to "dev.parthd.android.lint.AnDroidIssueRegistry")
    }
}

dependencies {
    compileOnly(libs.android.lint.api)

    testImplementation(libs.android.lint)
    testImplementation(libs.android.lint.tests)
    testImplementation(libs.junit)
}
