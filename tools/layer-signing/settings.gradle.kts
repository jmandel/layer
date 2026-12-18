// Included build: the dev.mandel.layer-signing Gradle plugin, used by every app
// build in this repo (android/, apps/dingdong, apps/nightstand, forks/antennapod, forks/voice).
// See docs/signing.md.
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "layer-signing"
