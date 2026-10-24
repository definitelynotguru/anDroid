plugins {
    alias(libs.plugins.android.library)
}

// Termux's terminal-emulator and terminal-view (Apache 2.0), merged into one module and changed to
// drive a remote terminal instead of a local process. See terminal/README.md.
android {
    namespace = "com.termux.view"
    compileSdk = 37

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(libs.androidx.annotation)
}
