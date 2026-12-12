plugins {
  id("voice.library")
}

// The layer client library is compiled from the monorepo's android/client sources (no copy).
// android/client builds with the layer's own AGP 8 / Kotlin 1.9 toolchain, so instead of
// including that module, this one adds its sources and its manifest (the provider permission and
// package visibility).
val layerClient = layout.projectDirectory.dir("../../../android/client/src/main")

android {
  sourceSets {
    getByName("main") {
      kotlin.directories.add(layerClient.dir("java").asFile.path)
      manifest.srcFile(layerClient.file("AndroidManifest.xml").asFile)
    }
    // Voice L's layer namespaces (meta-data), merged on top of the client's manifest.
    for (type in listOf("debug", "release")) {
      getByName(type) { manifest.srcFile(layout.projectDirectory.file("src/layer-namespaces/AndroidManifest.xml").asFile) }
    }
  }
}

// The client sources follow the layer repo's style, not Voice's warning settings.
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
  compilerOptions.allWarningsAsErrors.set(false)
}

dependencies {
  implementation(projects.core.common)
  implementation(projects.core.data.api)
  implementation(projects.core.initializer)
  implementation(projects.core.playback.api)

  implementation(libs.datastore)
  implementation(libs.lifecycle)
}
