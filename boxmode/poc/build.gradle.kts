plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Box Mode proof of concept: a separate app, installed beside AutoBridge and Google's Android Auto.
// :app does not depend on it. It has no Shizuku, ADB or root code: see the exclusion below.
android {
    namespace = "dev.autobridge.boxmode.poc"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.autobridge.boxmode.poc"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.1-poc"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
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
    implementation(project(":boxmode:core"))
    // For the theme engine's car look only. Shizuku comes along as an api dependency of :common;
    // leaving it out proves that Box Mode runs without it.
    implementation(project(":common")) { exclude(group = "dev.rikka.shizuku") }
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
