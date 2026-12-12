plugins {
    id("com.android.application")
    id("dev.mandel.layer-signing")
}

android {
    namespace = "com.jmandel.nightstand"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.jmandel.nightstand"
        minSdk = 33
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }

    sourceSets["main"].apply {
        manifest.srcFile("AndroidManifest.xml")
        java.setSrcDirs(listOf("src"))
        res.setSrcDirs(listOf("res"))
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation("com.google.mlkit:digital-ink-recognition:19.0.0")
}
