plugins {
  id("com.android.application")
  id("dev.mandel.layer-signing")
  kotlin("android")
}

android {
  namespace = "com.dingdong"
  compileSdk = 35
  buildToolsVersion = "35.0.0"

  defaultConfig {
    applicationId = "com.dingdong"
    minSdk = 28
    targetSdk = 35
    versionCode = 1
    versionName = "1.0"
  }

  buildFeatures { viewBinding = true }
  kotlinOptions { jvmTarget = "17" }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
}

dependencies {
  implementation("io.michaelrocks:libphonenumber-android:9.0.12")
  implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
  implementation("androidx.core:core-ktx:1.13.1")
  implementation("androidx.appcompat:appcompat:1.7.0")
  implementation("androidx.activity:activity-ktx:1.9.2")
  implementation("com.google.android.material:material:1.12.0")

  testImplementation("junit:junit:4.13.2")
  // android.jar's org.json is stubs; unit tests need the real one.
  testImplementation("org.json:json:20240303")
}