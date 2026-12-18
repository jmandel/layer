plugins {
    id("com.android.library")
    kotlin("android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// The suite's visual language (docs/VISUAL_LANGUAGE.md): theme, tokens, shared
// chrome and the pl_* vectors. Compose UI + Foundation + Material 3 only: no
// material-icons dependency, nothing from the vault, sync or network.
android {
    namespace = "dev.mandel.layer.design"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    resourcePrefix = "pl_"
    defaultConfig { minSdk = 30 }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    val compose = platform("androidx.compose:compose-bom:2024.09.03")
    implementation(compose)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    testImplementation("junit:junit:4.13.2")
}
