plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.autobridge.virtualruntime.poc"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.autobridge.virtualruntime.poc"
        minSdk = 30
        targetSdk = 36
        versionCode = 1
        versionName = "poc"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("guest"))
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

// The guest APK travels inside the harness, so the experiment needs no file import and no adb push.
val guestApk = tasks.register<Copy>("copyGuestApk") {
    dependsOn(":virtualruntime-sample:assembleDebug")
    from(rootProject.file("virtualruntime/sample/build/outputs/apk/debug")) { include("*.apk") }
    into(layout.buildDirectory.dir("guest"))
    rename { "sample.apk" }
}
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }.configureEach { dependsOn(guestApk) }

dependencies {
    implementation(project(":virtualruntime"))
}
