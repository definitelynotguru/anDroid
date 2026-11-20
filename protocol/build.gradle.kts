plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    api(libs.okhttp)
    api(libs.kotlinx.serialization.json)
    api(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver3)
    testImplementation(libs.kotlinx.coroutines.test)
}

val liveProperties = listOf("daemon", "relay", "record")

tasks.test {
    liveProperties.forEach { name ->
        providers.gradleProperty(name).orNull?.let { systemProperty(name, it) }
    }
    // Live runs talk to a real daemon, so a cached or up-to-date result would prove nothing.
    if (liveProperties.any { providers.gradleProperty(it).isPresent } || providers.environmentVariable("FACTORY_API_KEY").isPresent) {
        outputs.upToDateWhen { false }
        outputs.cacheIf { false }
    }
    systemProperty("fixtureDir", layout.projectDirectory.dir("src/test/resources/frames").asFile.absolutePath)
}
