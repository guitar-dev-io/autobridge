plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

// The receiving (head unit) end of an Android Auto link, reduced to what a secondary display needs:
// framing, the TLS handshake, service discovery with a main and a CLUSTER video sink, the media
// channel's flow control, and the navigation status messages. See docs/SECONDARY_PROJECTION.md.
//
// Written from the public protocol descriptions; no code from the projects studied for it is in
// here (they are CC BY-NC-SA and GPL-3.0, this project is MIT).
//
// Pure Kotlin on purpose: sockets and SSLEngine only, no MediaCodec and no Surface, so the whole
// session runs in a JVM test against a peer. The decoder is :app's H264Decoder.
//
// :app depends on this from the personal and lab flavors only, like :duoscreen.
android {
    namespace = "dev.autobridge.aareceiver"
    compileSdk = 36

    defaultConfig { minSdk = 29 }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions { unitTests { isReturnDefaultValues = true } }

    // The test peer plays the phone's side of the link. It is shared with :app's on-device test
    // and never compiled into anything that ships.
    sourceSets.getByName("test") { java.srcDir("src/testPeer/java") }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    implementation(project(":common"))
    testImplementation("junit:junit:4.13.2")
    // Throwaway certificates for the test peer, made at run time so no key is in the repository.
    testImplementation("org.bouncycastle:bcpkix-jdk15to18:1.81")
}
