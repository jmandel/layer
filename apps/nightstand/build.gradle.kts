plugins {
    id("com.android.application") version "8.5.2"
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
    sourceSets["test"].java.setSrcDirs(listOf("test"))

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation("com.google.mlkit:digital-ink-recognition:19.0.0")
    testImplementation("junit:junit:4.13.2")
    // android.jar's org.json is stubs; unit tests need the real one.
    testImplementation("org.json:json:20240303")
    // Real touch events, and a clock the tests can move.
    testImplementation("org.robolectric:robolectric:4.16")
}
