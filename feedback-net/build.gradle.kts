plugins {
    id("com.android.library")
}

android {
    namespace = "dev.pintiv.feedback.net"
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
    // The same Kotlin targets as feedback-core: readable from a host app on Kotlin 2.1.
    coreLibrariesVersion = "2.2.0"
    compilerOptions {
        apiVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_2)
        languageVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_2)
        // The module's own code (and its tests) uses its internal API freely.
        optIn.add("dev.pintiv.feedback.net.PintivInternalApi")
    }
}

dependencies {
    // No runtime dependencies: HttpURLConnection, org.json and the Android Keystore are all in the framework.
    // Test only: org.json's real implementation (android.jar only has stubs on the JVM; JSON license, test-only) and
    // SnakeYAML to read the API's OpenAPI contract in the contract test (Apache-2.0). The mock server is the JDK's own.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    testImplementation("org.yaml:snakeyaml:2.4")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:core:1.7.0")
}
