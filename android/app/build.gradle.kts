plugins {
    id("com.android.application")
    id("dev.mandel.layer-signing")
    kotlin("android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.mandel.layer"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "dev.mandel.layer"
        // 30: links :vault (the shared vault model, for "Waiting for you").
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
    }

    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions { unitTests.isReturnDefaultValues = true }

    packaging {
        jniLibs {
            // Extract native .so libraries (including LiteRT Google Tensor NPU dispatch/compiler plugins)
            // into context.applicationInfo.nativeLibraryDir.
            useLegacyPackaging = true
        }
    }

    sourceSets {
        getByName("test") {
            java.srcDir("src/helper/java")
        }
    }
}

val buildAgentHelperJar = tasks.register("buildAgentHelperJar") {
    val srcFile = file("src/helper/java/dev/mandel/layer/helper/AgentHelperMain.java")
    val classesDir = layout.buildDirectory.dir("intermediates/agentHelperClasses")
    val outAssetsDir = layout.buildDirectory.dir("generated/agentHelperAssets")
    inputs.file(srcFile)
    outputs.dir(outAssetsDir)
    doLast {
        val clsDir = classesDir.get().asFile
        val outDir = outAssetsDir.get().asFile
        clsDir.deleteRecursively()
        clsDir.mkdirs()
        outDir.mkdirs()

        val javaHome = System.getProperty("java.home")
        val javac = File(javaHome, "bin/javac").absolutePath
        val javacProc = ProcessBuilder(
            javac, "--release", "11", "-d", clsDir.absolutePath, srcFile.absolutePath
        ).inheritIO().start()
        check(javacProc.waitFor() == 0) { "javac failed compiling AgentHelperMain.java" }

        val classFiles = clsDir.walkTopDown().filter { it.isFile && it.extension == "class" }.map { it.absolutePath }.toList()
        val sdkDir = android.sdkDirectory
        val d8 = File(sdkDir, "build-tools/${android.buildToolsVersion}/d8").absolutePath
        val outJar = File(outDir, "layer-agent-helper.jar")
        outJar.delete()
        val d8Cmd = mutableListOf(d8, "--min-api", "30", "--output", outJar.absolutePath)
        d8Cmd.addAll(classFiles)
        val d8Proc = ProcessBuilder(d8Cmd).inheritIO().start()
        check(d8Proc.waitFor() == 0) { "d8 failed dexing AgentHelperMain.java" }
    }
}

android.sourceSets.getByName("main").assets.srcDir(buildAgentHelperJar)

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(files("libs/layercore.aar"))
    // The vault model (members, wraps, what counts as a request), shared with Codes and Pass;
    // not its crypto (vaultcore.aar), which only the vault apps link.
    implementation(project(":vault"))
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    val compose = platform("androidx.compose:compose-bom:2024.09.03")
    implementation(compose)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.21.0")
    implementation("com.google.mediapipe:tasks-audio:1.5.0") {
        // litertlm-android already brings litert-ynnpack:2.5.0 (drop-in replacement for litert
        // providing the same org.tensorflow.lite.* classes and libLiteRt.so with YNNPACK enabled).
        exclude(group = "com.google.ai.edge.litert", module = "litert")
    }
    implementation("com.google.ai.edge.litert:litert-npu-runtime-google-tensor:2.5.0")
    implementation(files("libs/sherpa-onnx-2.0.4.aar"))
    implementation("org.apache.commons:commons-compress:1.27.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

configurations.all {
    resolutionStrategy.eachDependency {
        if (requested.group == "androidx.lifecycle" && requested.version?.startsWith("2.10.") == true) {
            useVersion("2.8.6")
        }
        if (requested.group == "androidx.compose.runtime" && requested.version?.startsWith("1.9.") == true) {
            useVersion("1.7.3")
        }
    }
}
