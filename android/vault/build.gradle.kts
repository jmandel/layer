plugins {
    id("com.android.library")
    kotlin("android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// What the apps with a vault share (Pass, Codes): the member model and
// operations (core/vault's, mirrored), this phone's identity behind a
// biometric-bound Keystore key, the unlock session, the prompts, and the
// access card / allow dialog / devices screen. The Go crypto itself
// (libs/vaultcore.aar, built by ../build-core.sh) is linked by each app,
// which hands it in as a VaultCrypto.
android {
    namespace = "dev.mandel.layer.vault"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    // 30+: Keystore keys usable after a biometric *or* device-PIN prompt with a CryptoObject.
    defaultConfig { minSdk = 30 }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions { unitTests.isReturnDefaultValues = true }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    api(project(":client"))
    val compose = platform("androidx.compose:compose-bom:2024.09.03")
    implementation(compose)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.fragment:fragment-ktx:1.8.3")
    api("androidx.biometric:biometric:1.1.0")
    implementation("androidx.core:core-ktx:1.13.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
