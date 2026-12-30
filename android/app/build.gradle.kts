import java.security.MessageDigest
import java.util.zip.ZipFile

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
    testOptions {
        unitTests.isReturnDefaultValues = true
        // Robolectric's Android IoBridge accesses FileDescriptor.fd when closing a ParcelFileDescriptor.
        unitTests.all { it.jvmArgs("--add-opens=java.base/java.io=ALL-UNNAMED") }
    }

    sourceSets {
        getByName("test") {
            java.srcDir("src/helper/java")
        }
    }
}

abstract class BuildAgentHelperJarTask : DefaultTask() {
    @get:InputFile
    abstract val srcFile: RegularFileProperty

    @get:Internal
    abstract val classesDir: DirectoryProperty

    @get:Internal
    abstract val sdkDir: Property<File>

    @get:Internal
    abstract val buildToolsVersionProp: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun run() {
        val clsDir = classesDir.get().asFile
        val outDir = outputDir.get().asFile
        clsDir.deleteRecursively()
        clsDir.mkdirs()
        outDir.mkdirs()

        val javaHome = System.getProperty("java.home")
        val javac = File(javaHome, "bin/javac").absolutePath
        val javacProc = ProcessBuilder(
            javac, "--release", "11", "-d", clsDir.absolutePath, srcFile.get().asFile.absolutePath
        ).inheritIO().start()
        check(javacProc.waitFor() == 0) { "javac failed compiling AgentHelperMain.java" }

        val classFiles = clsDir.walkTopDown().filter { it.isFile && it.extension == "class" }.map { it.absolutePath }.toList()
        val d8 = File(sdkDir.get(), "build-tools/${buildToolsVersionProp.get()}/d8").absolutePath
        val outJar = File(outDir, "layer-agent-helper.jar")
        outJar.delete()
        val d8Cmd = mutableListOf(d8, "--min-api", "30", "--output", outJar.absolutePath)
        d8Cmd.addAll(classFiles)
        val d8Proc = ProcessBuilder(d8Cmd).inheritIO().start()
        check(d8Proc.waitFor() == 0) { "d8 failed dexing AgentHelperMain.java" }
        check(outJar.isFile && outJar.length() > 0L) { "d8 produced empty layer-agent-helper.jar" }
    }
}

val buildAgentHelperJar = tasks.register<BuildAgentHelperJarTask>("buildAgentHelperJar") {
    srcFile.set(file("src/helper/java/dev/mandel/layer/helper/AgentHelperMain.java"))
    classesDir.set(layout.buildDirectory.dir("intermediates/agentHelperClasses"))
    sdkDir.set(provider { android.sdkDirectory })
    buildToolsVersionProp.set(android.buildToolsVersion)
    outputDir.set(layout.buildDirectory.dir("generated/agentHelperAssets"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(
            buildAgentHelperJar,
            BuildAgentHelperJarTask::outputDir,
        )
    }
}

tasks.configureEach {
    if (name == "assembleRelease" || name == "assembleDebug") {
        doLast {
            val variant = if (name == "assembleRelease") "release" else "debug"
            val apkDir = layout.buildDirectory.dir("outputs/apk/$variant").get().asFile
            val apks = apkDir.listFiles { f -> f.isFile && f.extension == "apk" }.orEmpty()
            check(apks.isNotEmpty()) { "Expected packaged APK in $apkDir" }
            for (apk in apks) {
                ZipFile(apk).use { zf ->
                    val entry = zf.getEntry("assets/layer-agent-helper.jar")
                    check(entry != null && entry.size > 0L) {
                        "Packaging invariant violated: ${apk.name} is missing assets/layer-agent-helper.jar"
                    }
                }
            }
        }
    }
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
    implementation("androidx.work:work-runtime-ktx:2.10.0")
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
    implementation(files("libs/sherpa-onnx-2.0.4.aar"))
    // Optional ARMv9 SME2 native bundle built by tools/build-zonos3-aar; when absent (e.g. CI),
    // Zonos3Native.isAvailable() returns false and Layer hides ZONOS3-Mini cleanly.
    if (file("libs/zonos3-android.aar").isFile) {
        implementation(files("libs/zonos3-android.aar"))
    }
    implementation("org.apache.commons:commons-compress:1.27.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16")
    testImplementation("org.json:json:20240303")
}

val checkZonos3AarFreshness by tasks.registering {
    val jniSrc = rootProject.file("zonos3-jni/zonos3_jni.cpp")
    val cpuCheckSrc = rootProject.file("zonos3-jni/zonos3_cpucheck.c")
    val aarFile = file("libs/zonos3-android.aar")
    onlyIf { aarFile.isFile }
    inputs.file(jniSrc).optional()
    inputs.file(cpuCheckSrc).optional()
    inputs.file(aarFile).optional()
    doLast {
        if (!jniSrc.isFile || !cpuCheckSrc.isFile || !aarFile.isFile) return@doLast
        val md = MessageDigest.getInstance("SHA-256")
        md.update(jniSrc.readBytes())
        md.update(cpuCheckSrc.readBytes())
        val srcHash = md.digest().joinToString("") { "%02x".format(it) }
        val aarHash = ZipFile(aarFile).use { zip ->
            zip.getEntry("META-INF/zonos3-jni.sha256")?.let { entry ->
                zip.getInputStream(entry).bufferedReader().use { it.readText().trim() }
            }
        }
        if (aarHash != srcHash) {
            throw GradleException(
                "libs/zonos3-android.aar is stale (embedded=$aarHash vs native sources=$srcHash). " +
                    "Run tools/build-zonos3-aar before building."
            )
        }
    }
}

tasks.named("preBuild") {
    dependsOn(checkZonos3AarFreshness)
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
