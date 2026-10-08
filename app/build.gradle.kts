plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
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
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            // Until a release key exists, release builds use the local debug key so they install on a phone.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    buildFeatures {
        compose = true
    }

    sourceSets.getByName("test").resources.directories += "src/main/res"
    val manifestPath = file("src/main/AndroidManifest.xml").absolutePath
    testOptions {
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

    testImplementation(libs.junit)
}
