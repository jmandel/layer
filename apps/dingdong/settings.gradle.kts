pluginManagement {
    // Signs every app with the layer key + lineage (docs/signing.md).
    includeBuild("../../tools/layer-signing")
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

rootProject.name = "RegexAlerts"
include(":app", ":nightstand")
