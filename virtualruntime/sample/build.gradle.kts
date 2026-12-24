plugins { id("com.android.application") }

// The trusted guest: a plain APK with its own resources, theme, custom view and preferences.
// It knows nothing about the runtime.
android {
    namespace = "dev.autobridge.vrsample"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.autobridge.vrsample"
        minSdk = 30
        targetSdk = 36
        versionCode = 1
        versionName = "1"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
