plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// A separate app, never a dependency of :app. It carries no Wayondroid (GPL-3.0) code: it only
// measures whether this phone would let a rootless guest's process tree live. See README.md.
android {
    namespace = "dev.autobridge.poc.wayondroid"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.autobridge.poc.wayondroid"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.1-poc"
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
    testImplementation("junit:junit:4.13.2")
}
