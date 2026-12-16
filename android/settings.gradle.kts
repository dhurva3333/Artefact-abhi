pluginManagement {
    // Resolve Kotlin's Compose compiler implementation directly from Maven Central.
    // The plugin marker lookup through the Plugin Portal intermittently fails on CI even
    // though the versioned compiler plugin artifact is published.
    resolutionStrategy {
        eachPlugin {
            if (requested.id.id == "org.jetbrains.kotlin.plugin.compose") {
                useModule("org.jetbrains.kotlin:compose-compiler-gradle-plugin:${requested.version}")
            }
        }
    }
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        // The same Google-hosted Maven Central mirror used for app dependencies also
        // serves Kotlin's Compose compiler plugin when Maven Central throttles CI runners.
        maven {
            name = "MavenCentralGoogleMirrorForPlugins"
            url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

@Suppress("UnstableApiUsage")
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // Google-hosted Maven Central mirror reduces CI failures when repo.maven.apache.org
        // rate-limits GitHub-hosted runners (HTTP 429). Keep Maven Central as the fallback.
        maven {
            name = "MavenCentralGoogleMirror"
            url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
    }
}

rootProject.name = "Artefact"
include(":app")
include(":backdrop")
