pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // JitPack for exactly one library and its SPAKE2 dependency: libadb-android, which Duo
        // Screen's ADB backend uses to pair with and connect to this phone's own Wireless
        // debugging. Nothing else may resolve from here (exclusive content), so a typo or a
        // look-alike group elsewhere in the build cannot be served by JitPack.
        exclusiveContent {
            forRepository { maven("https://jitpack.io") }
            filter {
                includeModule("com.github.MuntashirAkon", "libadb-android")
                includeGroup("com.github.MuntashirAkon.spake2-java")
            }
        }
    }
}

rootProject.name = "AutoBridge"
include(":app")
include(":common")
include(":duoscreen")
include(":whisper")
include(":desktopbrowser")
include(":obd")

// Box Mode research (boxmode/README.md): AutoBridge drawing its own car screen and projecting it
// itself. Off by default, and nothing above depends on it: without the property these modules are
// not part of the build at all, so no variant of the app can pick them up.
//
//   ./gradlew -Pautobridge.boxMode=true :boxmode:core:test :boxmode:poc:assembleDebug
if (providers.gradleProperty("autobridge.boxMode").orNull == "true") {
    include(":boxmode:core")
    include(":boxmode:poc")
}
