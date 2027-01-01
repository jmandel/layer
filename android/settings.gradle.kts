pluginManagement {
    // Signs every app with the layer key + lineage (docs/signing.md).
    includeBuild("../tools/layer-signing")
    includeBuild("../tools/compose-guard")
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "layer"
include(":app", ":client", ":design", ":vault", ":totp", ":pass", ":adcut", ":adcut-media3", ":pods", ":reed", ":scroll", ":leaf", ":helm")
