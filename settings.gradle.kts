pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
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

rootProject.name = "OpenDroid"

include(
    ":app",
    ":core:engine-api",
    ":core:engine-wayondroid",
    ":core:instance-manager",
    ":core:image-manager",
    ":core:permission-manager",
    ":bridge:location",
    ":bridge:sensors",
    ":bridge:camera",
    ":bridge:audio",
    ":samples:probe",
)
