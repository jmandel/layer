plugins {
    id("com.android.application")
    id("dev.mandel.layer-signing")
    kotlin("android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.mandel.layer.pass"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "dev.mandel.layer.pass"
        // 30+: Keystore keys usable after a biometric *or* device-PIN prompt with a CryptoObject.
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "0.1-test"
    }

    buildFeatures { compose = true; buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":client"))
    implementation(project(":design"))
    // The shared vault flow, and core/vaultmobile (built by ../build-core.sh): the vault's crypto, in this process.
    implementation(project(":vault"))
    implementation(files("../vault/libs/vaultcore.aar"))
    val compose = platform("androidx.compose:compose-bom:2024.09.03")
    implementation(compose)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.fragment:fragment-ktx:1.8.3")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.core:core-ktx:1.13.1")
    // Android Password Store's form parser (LGPL-3.0), for autofill.
    implementation("com.github.android-password-store:autofill-parser:1.1.2")
    testDebugImplementation(compose)
    testDebugImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("org.robolectric:robolectric:4.16")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
