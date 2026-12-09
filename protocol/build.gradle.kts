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

val testForks = providers.gradleProperty("testMaxParallelForks").map(String::toInt).orElse(1)

tasks.test {
    maxParallelForks = testForks.get().coerceAtLeast(1)
    jvmArgs("-XX:+TieredCompilation", "-XX:TieredStopAtLevel=1", "-XX:ReservedCodeCacheSize=128m", "-XX:+UseSerialGC")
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
