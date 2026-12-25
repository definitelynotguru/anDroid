plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "dev.parthd.android"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.parthd.android"
        minSdk = 26
        targetSdk = 37
        versionCode = 6
        versionName = "0.2.2"
    }

    // Each machine has its own debug key, and Android refuses to update an app signed with another
    // key. A shared key named in ~/.gradle/gradle.properties (see docs/PLAN.md) lets an APK built on
    // any machine install over one built on another.
    val sharedKey = providers.gradleProperty("anDroidKeystore").orNull
    if (sharedKey != null) {
        fun shared(name: String) = providers.gradleProperty(name).orNull
            ?: error("anDroidKeystore is set, so $name must be set too. See docs/PLAN.md.")
        val keystore = file(sharedKey)
        check(keystore.isFile) { "anDroidKeystore points at $keystore, which is not a file. See docs/PLAN.md." }
        signingConfigs.create("shared") {
            storeFile = keystore
            storePassword = shared("anDroidKeystorePassword")
            keyAlias = shared("anDroidKeyAlias")
            keyPassword = shared("anDroidKeyPassword")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Until a release key exists, release builds use the shared key if one is set, else this machine's debug key.
            signingConfig = signingConfigs.findByName("shared") ?: signingConfigs.getByName("debug")
        }
    }

    buildFeatures {
        compose = true
    }

    sourceSets.getByName("test").resources.directories += "src/main/res"
    // The captured daemon frames, so chat tests replay the same streams the protocol tests decode.
    sourceSets.getByName("test").resources.directories += "../protocol/src/test/resources"
    val manifestPath = file("src/main/AndroidManifest.xml").absolutePath
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all { it.systemProperty("app.manifest", manifestPath) }
    }

    lint {
        warningsAsErrors = true
        // Version-bump nags change daily with no code change, so they must not fail the build.
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion")
    }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.foundation)
    implementation(libs.compose.ui)
    implementation(libs.compose.animation)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.process)
    implementation(libs.browser)
    implementation(libs.exifinterface)
    implementation(libs.datastore.preferences)
    implementation(libs.window)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.commonmark)
    implementation(libs.commonmark.tables)
    implementation(libs.commonmark.strikethrough)
    implementation(libs.commonmark.autolink)
    implementation(libs.commonmark.tasklist)
    implementation(libs.highlights)
    implementation(libs.jlatexmath)
    implementation(project(":protocol"))
    implementation(project(":terminal"))
    lintChecks(project(":lint-checks"))

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver3)
    testImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
}

val explicitLintChecksTest = gradle.startParameter.taskNames.any { it.endsWith(":lint-checks:test") }
if (!explicitLintChecksTest) {
    tasks.matching { it.name == "testDebugUnitTest" }.configureEach {
        dependsOn(":lint-checks:test")
    }
}

val testForks = providers.gradleProperty("testMaxParallelForks").map(String::toInt).orElse(1)
tasks.withType<Test>().configureEach {
    // Each Robolectric fork needs 1 GB heap; Gradle's 512 MB default runs out of heap.
    maxHeapSize = "1g"
    maxParallelForks = testForks.get().coerceAtLeast(1)
    jvmArgs("-XX:+TieredCompilation", "-XX:TieredStopAtLevel=1", "-XX:ReservedCodeCacheSize=128m", "-XX:+UseSerialGC")
    // A live run talks to the real Factory API, so a cached result would prove nothing.
    if (providers.environmentVariable("FACTORY_API_KEY").isPresent) {
        outputs.upToDateWhen { false }
        outputs.cacheIf { false }
    }
}
