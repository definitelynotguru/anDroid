plugins {
    `java-library`
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(17)
}

val testStubs by sourceSets.creating

val testStubsJar by tasks.registering(Jar::class) {
    archiveBaseName.set("lint-test-stubs")
    from(testStubs.output)
}

tasks.jar {
    manifest {
        attributes("Lint-Registry-v2" to "dev.parthd.android.lint.AnDroidIssueRegistry")
    }
}

tasks.test {
    dependsOn(testStubsJar)
    jvmArgs("-XX:+TieredCompilation", "-XX:TieredStopAtLevel=1", "-XX:ReservedCodeCacheSize=128m", "-XX:+UseSerialGC")
    val stubsJarFile = testStubsJar.flatMap { it.archiveFile }
    inputs.file(stubsJarFile).withPropertyName("lintTestStubsJar")
    doFirst {
        systemProperty("lint.test.stubs.jar", stubsJarFile.get().asFile.absolutePath)
    }
}

dependencies {
    compileOnly(libs.android.lint.api)

    testImplementation(libs.android.lint)
    testImplementation(libs.android.lint.tests)
    testImplementation(libs.junit)
}
