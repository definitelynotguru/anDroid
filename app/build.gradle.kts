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
        versionCode = 1
        versionName = "0.1.0"
        // libghostty ships its VT core as a native library per ABI, about 2 MB each. arm64 covers phones
        // and Apple Silicon emulators; x86_64 covers ChromeOS and Intel emulators, which lint requires.
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Until a release key exists, release builds use the local debug key so they install on a phone.
            signingConfig = signingConfigs.getByName("debug")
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
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.commonmark)
    implementation(libs.commonmark.tables)
    implementation(libs.commonmark.strikethrough)
    implementation(libs.commonmark.autolink)
    implementation(libs.commonmark.tasklist)
    implementation(libs.highlights)
    implementation(libs.jlatexmath)
    implementation(project(":protocol"))
    implementation(libs.libghostty.android)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver3)
    testImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
}

tasks.withType<Test>().configureEach {
    // A live run talks to the real Factory API, so a cached result would prove nothing.
    if (providers.environmentVariable("FACTORY_API_KEY").isPresent) {
        outputs.upToDateWhen { false }
        outputs.cacheIf { false }
    }
}
