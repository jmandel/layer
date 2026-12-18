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

    sourceSets {
        getByName("main") {
            assets.srcDir(layout.buildDirectory.dir("generated/agentHelperAssets"))
        }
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
    outputs.file(outAssetsDir.map { it.file("layer-agent-helper.jar") })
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

tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }.configureEach {
    dependsOn(buildAgentHelperJar)
}
tasks.matching { it.name.startsWith("generate") && it.name.endsWith("Assets") }.configureEach {
    dependsOn(buildAgentHelperJar)
}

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
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
