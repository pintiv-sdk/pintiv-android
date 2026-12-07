import com.android.build.api.dsl.LibraryExtension

plugins {
    id("com.android.library") version "9.5.3" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0" apply false
}

// The published coordinates: group com.pintiv, every module at the one version in gradle.properties
// (pintiv.version), which the SDK also reports (ApiClient.SDK_VERSION). The Gradle module names stay; only the
// published artifact IDs differ.
val pintivVersion: String = providers.gradleProperty("pintiv.version").get()
val artifactIds = mapOf(
    "feedback-ui" to "pintiv",
    "feedback-compose" to "pintiv-compose",
    "feedback-core" to "pintiv-core",
    "feedback-net" to "pintiv-net",
)
val descriptions = mapOf(
    "feedback-ui" to "pintiv for Android: visual feedback from inside your app. The Pintiv entry point and the " +
        "feedback UI; the one artifact an app adds.",
    "feedback-compose" to "pintiv for Android: masks for Jetpack Compose (Modifier.pintivMask()).",
    "feedback-core" to "pintiv for Android: screen capture and masking, in memory. A dependency of com.pintiv:pintiv.",
    "feedback-net" to "pintiv for Android: the client for pintiv's API. A dependency of com.pintiv:pintiv.",
)

// Where publishing writes: a Maven repository in a folder (-Ppintiv.publishDir=<dir>, default build/maven), never
// a remote. Signing and the upload to Maven Central happen after the build, on the exact files written here.
val publishDir = providers.gradleProperty("pintiv.publishDir")
    .map { file(it) }
    .orElse(layout.buildDirectory.dir("maven").map { it.asFile })

subprojects {
    group = "com.pintiv"
    version = pintivVersion

    pluginManager.withPlugin("com.android.library") {
        val module = project.name
        val artifact = artifactIds[module] ?: error("No published artifact ID for :$module")
        pluginManager.apply("maven-publish")

        extensions.configure<LibraryExtension> {
            publishing {
                singleVariant("release") {
                    withSourcesJar()
                    withJavadocJar()
                }
            }
        }

        afterEvaluate {
            extensions.configure<PublishingExtension> {
                publications {
                    create<MavenPublication>("release") {
                        from(components["release"])
                        groupId = "com.pintiv"
                        artifactId = artifact
                        version = pintivVersion
                        pom {
                            name.set(artifact)
                            description.set(descriptions.getValue(module))
                            url.set("https://pintiv.com")
                            licenses {
                                license {
                                    name.set("Apache-2.0")
                                    url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                                    distribution.set("repo")
                                }
                            }
                            developers {
                                developer {
                                    id.set("pintiv")
                                    name.set("pintiv")
                                    email.set("support@pintiv.com")
                                    organization.set("pintiv")
                                    organizationUrl.set("https://pintiv.com")
                                }
                            }
                            scm {
                                url.set("https://github.com/pintiv-sdk/pintiv-android")
                                connection.set("scm:git:https://github.com/pintiv-sdk/pintiv-android.git")
                                developerConnection.set("scm:git:https://github.com/pintiv-sdk/pintiv-android.git")
                            }
                        }
                    }
                }
                repositories {
                    maven {
                        name = "folder"
                        url = uri(publishDir.get())
                    }
                }
            }
        }
    }
}
