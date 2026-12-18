plugins {
    `java-gradle-plugin`
}

// Multiple host builds with different Gradle versions build this plugin; keep their
// outputs apart so they don't recompile over each other.
layout.buildDirectory.set(layout.projectDirectory.dir("build/gradle-${gradle.gradleVersion}"))

dependencies {
    // Supplied at runtime by the host build's AGP (8.5 to 9.x); only stable
    // public APIs are used.
    compileOnly("com.android.tools.build:gradle-api:8.5.2")
    compileOnly("com.android.tools.build:apksig:8.5.2")
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
}

gradlePlugin {
    plugins {
        create("layerSigning") {
            id = "dev.mandel.layer-signing"
            implementationClass = "dev.mandel.layersigning.LayerSigningPlugin"
        }
    }
}
