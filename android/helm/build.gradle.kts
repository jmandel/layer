plugins {
    id("com.android.application")
    id("dev.mandel.layer-signing")
    kotlin("android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Helm: an agent that works in its own hidden screens on the phone (docs/proposals/agent-chat.md).
// Models come from Layer's shared inference; the HelmServer class runs as the shell user.
android {
    namespace = "dev.mandel.layer.helm"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "dev.mandel.layer.helm"
        minSdk = 34
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
    }

    buildFeatures {
        compose = true
        buildConfig = true
        aidl = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        // Robolectric's Android IoBridge accesses FileDescriptor.fd when closing a ParcelFileDescriptor.
        unitTests.all { it.jvmArgs("--add-opens=java.base/java.io=ALL-UNNAMED") }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":client"))
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.re2j:re2j:1.8")
    implementation(project(":design"))

    val compose = platform("androidx.compose:compose-bom:2024.09.03")
    implementation(compose)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.webkit:webkit:1.15.0")
    implementation("androidx.window:window:1.5.0")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Each chat's programs run in an engine of their own.
    implementation("io.github.dokar3:quickjs-kt:1.1.4")
    // Reads text that apps draw without describing it. The model comes with Google Play services.
    implementation("com.google.android.gms:play-services-mlkit-text-recognition:19.0.2")

    androidTestImplementation(compose)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test:runner:1.5.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    // Android's own database code and SQLite, on a desktop.
    testImplementation("org.robolectric:robolectric:4.16")
    // The engine as built for a desktop, to run programs in tests.
    testRuntimeOnly("io.github.dokar3:quickjs-kt-jvm:1.1.4")
}

configurations.matching { it.name.endsWith("UnitTestRuntimeClasspath") }.configureEach { exclude("io.github.dokar3", "quickjs-kt-android") }
