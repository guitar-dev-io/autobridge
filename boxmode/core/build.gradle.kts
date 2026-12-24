plugins {
    id("org.jetbrains.kotlin.jvm")
}

// Box Mode's engine without Android: wire format, session, safety gate, layout and touch routing.
// Plain JVM so all of it runs in unit tests and against a desktop head unit.
//
// Independent MIT code. AARE and Open Android Auto (GPL-3.0) were studied for behaviour and field
// numbers only; no file, .proto included, comes from them. See boxmode/README.md, "License".

// Duo Screen's pane geometry is reused as it is. :duoscreen itself cannot be a dependency: it
// brings the Shizuku and ADB backends, which Box Mode must not contain. These two files have no
// Android or privileged code, so they are compiled from their one source. If Box Mode is ever
// integrated they should move to :common instead.
val sharedPaneGeometry by tasks.registering(Sync::class) {
    from(rootProject.file("duoscreen/src/main/java")) {
        include("dev/autobridge/duoscreen/layout/DuoScreenLayout.kt")
        include("dev/autobridge/duoscreen/layout/DuoScreenPaneSet.kt")
    }
    into(layout.buildDirectory.dir("generated/paneGeometry"))
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
    sourceSets.named("main") { kotlin.srcDir(sharedPaneGeometry) }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
