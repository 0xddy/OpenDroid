plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val generatedGuestAssetsDir = layout.buildDirectory.dir("generated/guestAssets")

android {
    namespace = "io.opendroid.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.opendroid.app"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0-dev"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
        debug {
            isDebuggable = true
        }
    }

    sourceSets {
        getByName("main") {
            assets.srcDir(generatedGuestAssetsDir)
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            // Required so executable helpers (libvine_helper.so, libtawcroot.so, libbinderd.so, etc.)
            // are extracted into applicationInfo.nativeLibraryDir on install.
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    testOptions {
        unitTests {
            isReturnDefaultValues = true
        }
    }
}

val buildGuestHals = tasks.register<Exec>("buildGuestHals") {
    description = "Compiles ARM64 guest binaries (opendroid-su, opendroid-sensors, opendroid-camera) into generated assets."
    val scriptFile = rootProject.file("scripts/build_guest_hals.sh")
    inputs.file(scriptFile)
    inputs.dir(rootProject.file("guest"))
    outputs.dir(generatedGuestAssetsDir)

    doFirst {
        val outGuestDir = generatedGuestAssetsDir.get().dir("guest").asFile
        outGuestDir.mkdirs()
        commandLine(
            "bash",
            scriptFile.absolutePath,
            "--out-dir",
            outGuestDir.absolutePath,
        )
    }
}

tasks.configureEach {
    if (name.startsWith("merge") && name.endsWith("Assets")) {
        dependsOn(buildGuestHals)
    }
}

tasks.named("preBuild") {
    dependsOn(buildGuestHals)
}

dependencies {
    implementation(project(":core:engine-api"))
    implementation(project(":core:instance-manager"))
    implementation(project(":core:image-manager"))
    implementation(project(":core:permission-manager"))
    implementation(project(":core:engine-wayondroid"))
    implementation(project(":bridge:location"))
    implementation(project(":bridge:sensors"))
    implementation(project(":bridge:camera"))
    implementation(project(":bridge:audio"))

    implementation(libs.core.ktx)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.ktx)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.navigation.compose)
    implementation(libs.coroutines.android)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)

    debugImplementation(libs.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
}
