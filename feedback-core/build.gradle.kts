plugins {
    id("com.android.library")
}

android {
    namespace = "dev.pintiv.feedback.core"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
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

    // An Android API newer than minSdk (24) without a version check fails the build: lint's NewApi is an error, and
    // any lint error stops it. Android 7 crashed on exactly that.
    lint {
        error += "NewApi"
        abortOnError = true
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
    // No runtime dependencies: the library uses the Android framework and the Kotlin standard library only.
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:core:1.7.0")
}
