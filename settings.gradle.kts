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
        exclusiveContent {
            forRepository { maven("https://jitpack.io") }
            filter {
                includeModule("com.github.MuntashirAkon", "libadb-android")
                includeModule("com.github.MuntashirAkon.spake2-java", "spake2-android")
            }
        }
    }
}

rootProject.name = "OpenDroid"

include(
    // Application layer (Android UI shell + ViewModel + foreground service)
    ":app",
    // Engine layer (contracts, Wayondroid native adapter, zero-fingerprint guest HALs, runtime facade)
    ":engine:api",
    ":engine:wayondroid",
    ":engine:guest-hals",
    ":engine:runtime",
    // Pure Kotlin/JVM domain layer
    ":core:image-manager",
    ":core:permission-manager",
    ":core:instance-manager",
    // Hardware bridge layer (JVM channel brokers + Android host drivers/server)
    ":bridge:location",
    ":bridge:sensors",
    ":bridge:camera",
    ":bridge:audio",
    ":bridge:android",
    // Standalone verification probe APK and 3D graphics benchmark APK
    ":samples:probe",
    ":samples:bench3d",
)
