import com.android.build.api.dsl.ApplicationExtension

plugins {
    id("com.android.application") version "8.5.2" apply false
    id("com.android.library") version "8.5.2" apply false
    id("org.jetbrains.kotlin.android") version "2.3.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.3.21" apply false
}

// Shared release shrinking, ABI filtering, locale trimming, and packaging
// hygiene for every Layer Android app (:pods, :app, :totp, :pass).
//
// Pass -Pabi=x86_64 to build R8-shrunk release APKs for the local emulator, or
// -Pabi=universal for multi-ABI release APKs. Default release ABI is arm64-v8a;
// debug builds keep all ABIs for local emulator + device workflows.
val releaseAbiSpec = (providers.gradleProperty("abi").orNull ?: "arm64-v8a").trim()

subprojects {
    pluginManager.withPlugin("com.android.application") {
        extensions.configure<ApplicationExtension> {
            defaultConfig {
                resourceConfigurations += listOf("en")
            }

            buildTypes {
                getByName("release") {
                    isMinifyEnabled = true
                    isShrinkResources = true
                    proguardFiles(
                        getDefaultProguardFile("proguard-android-optimize.txt"),
                        "proguard-rules.pro",
                    )
                    if (releaseAbiSpec.isNotEmpty() && !releaseAbiSpec.equals("universal", ignoreCase = true)) {
                        ndk {
                            abiFilters += releaseAbiSpec
                                .split(",")
                                .map { it.trim() }
                                .filter { it.isNotEmpty() }
                        }
                    }
                }
            }

            packaging {
                resources {
                    excludes += setOf(
                        "META-INF/LICENSE*",
                        "META-INF/AL2.0",
                        "META-INF/LGPL2.1",
                        "META-INF/NOTICE*",
                        "META-INF/*.kotlin_module",
                        "DebugProbesKt.bin",
                        "kotlin-tooling-metadata.json",
                        "kotlin/**",
                        "META-INF/com.android.tools/**",
                        "META-INF/androidx.*.version",
                        "META-INF/kotlinx_*.version",
                    )
                }
                jniLibs {
                    // Compress native .so libraries (e.g. libgojni.so) inside the APK.
                    useLegacyPackaging = true
                }
            }
        }
    }
}
