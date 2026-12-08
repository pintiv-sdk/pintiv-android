plugins {
    id("com.android.library")
}

android {
    namespace = "dev.pintiv.feedback.ui"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    // Every resource the library adds starts with pintiv_, so it never clashes with the host app's.
    resourcePrefix = "pintiv_"

    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = false
    }
}

kotlin {
    explicitApi()
    // The same Kotlin targets as feedback-core: readable from a host app on Kotlin 2.1.
    coreLibrariesVersion = "2.2.0"
    compilerOptions {
        apiVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_2)
        languageVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_2)
        // feedback-core's pintiv-only API (the pins' anchors, M2q2) is used throughout the feedback UI.
        optIn.add("dev.pintiv.feedback.core.PintivDebugApi")
    }
}

dependencies {
    // The feedback UI is built with Android Views and the framework only: no AndroidX, no Material Components,
    // no Compose (Compose would add ~0.96 MB to a host that doesn't use it).
    api(project(":feedback-core"))
    // pintiv's networking (config, submissions, sign-in): no third-party dependency either. Internal to the SDK.
    implementation(project(":feedback-net"))
    testImplementation("junit:junit:4.13.2")
    // Test only: org.json's real implementation, for the chooser's entry tests (android.jar has stubs on the JVM; the
    // same version feedback-net's tests use).
    testImplementation("org.json:json:20250517")
}
