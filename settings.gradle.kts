pluginManagement {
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
        // NewPipeExtractor 及其 nanojson 依赖发布在 JitPack
        maven { url = uri("https://jitpack.io") }
    }
}

rootProject.name = "CCTVLive"
include(":app")
