plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

// Google's own place search, behind -Pautobridge.googlePlaces: the Places UI Kit components in one
// screen of their own. A module and not a source set, so that the SDK, its manifest entries and
// everything it brings along leave the build together. :app names the screen, not its classes.
android {
    namespace = "dev.autobridge.googleplaces"
    compileSdk = 36

    defaultConfig {
        minSdk = 29
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // The last line before Jetpack Compose came along with it (6.x), which would lift the Compose
    // version :app is pinned to. Under the Google Maps Platform terms, not an open-source licence.
    implementation("com.google.android.libraries.places:places:5.2.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
}
