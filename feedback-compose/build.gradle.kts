plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.pintiv.feedback.compose"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    explicitApi()
    // Host apps may build with an older Kotlin (React Native apps often use 2.1): compile to Kotlin 2.2's
    // metadata and API (readable from Kotlin 2.1; 2.2 is the oldest the 2.5 compiler emits), with a 2.2 stdlib.
    coreLibrariesVersion = "2.2.0"
    compilerOptions {
        apiVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_2)
        languageVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_2)
    }
}

dependencies {
    api(project(":feedback-core"))
    // 2026.06.01 (Compose 1.11.4) is the newest BOM that compiles against android-36; 1.12+ needs compileSdk 37.
    // Compose UI only: an app that uses this module already has it. No other dependency.
    // compileOnly: the module adds no Compose dependency of its own and never upgrades the host app's Compose.
    // The host needs Compose UI 1.8 or later (SemanticsProperties.ContentType).
    compileOnly(platform("androidx.compose:compose-bom:2026.06.01"))
    compileOnly("androidx.compose.ui:ui")
    // `Modifier.pintivFeedbackButton` only (its `clickable`): Material apps have Foundation already; compileOnly as UI.
    compileOnly("androidx.compose.foundation:foundation")
}
