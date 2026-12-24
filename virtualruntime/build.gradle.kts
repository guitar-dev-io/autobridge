plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

// Runs a trusted APK's Activity inside this app's own processes, on this app's own VirtualDisplay,
// with ordinary app permissions only. No third-party code, no hooks. Research: nothing in :app
// depends on it.
android {
    namespace = "dev.autobridge.virtualruntime"
    compileSdk = 36
    // ResourcesLoader (guest resources without hidden APIs) is API 30.
    defaultConfig { minSdk = 30 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
