import com.android.build.api.artifact.SingleArtifact

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val generatedBundledAddonsDir = layout.buildDirectory.dir("generated/bundledAddons")

android {
    namespace = "io.opendroid.app"
    compileSdk = 36

    sourceSets {
        getByName("main") {
            assets.srcDir(generatedBundledAddonsDir)
        }
    }

    androidResources {
        // Bundled ROMs (.vrom), GApps ZIPs, LSPosed APKs/DEX/SO, and Aurora Store are already compressed/native.
        noCompress += listOf("zip", "apk", "dex", "so", "vrom")
    }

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
            // contributed by :engine:wayondroid are extracted into applicationInfo.nativeLibraryDir on install.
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

val prepareBundledAddons = tasks.register<Exec>("prepareBundledAddons") {
    description = "Stages offline-bundled ROMs (A13/A16), GMS (A13/A16), Vector/LSPosed, and Aurora Store into APK assets."
    val scriptFile = rootProject.file("scripts/prepare_bundled_addons.py")
    val repoImagesDir = rootProject.file("images")
    inputs.file(scriptFile)
    val cache = providers.environmentVariable("OPENDROID_ADDONS_CACHE")
        .orElse("${System.getProperty("user.home")}/AndroidDev/addons-cache")
    inputs.property("addonsCache", cache)
    inputs.files(fileTree(cache) { include("roms/*.vrom", "*.vrom") })
    inputs.files(fileTree(repoImagesDir) { include("*.vrom") })
    outputs.dir(generatedBundledAddonsDir)

    doFirst {
        val outDir = generatedBundledAddonsDir.get().asFile
        outDir.mkdirs()
        commandLine(
            "python3",
            scriptFile.absolutePath,
            "--repo-images-dir",
            repoImagesDir.absolutePath,
            "--out-dir",
            outDir.absolutePath,
        )
    }
}

tasks.configureEach {
    if ((name.startsWith("merge") || name.startsWith("compress") || name.startsWith("package")) && name.endsWith("Assets")) {
        dependsOn(prepareBundledAddons)
    }
}

tasks.named("preBuild") {
    dependsOn(prepareBundledAddons)
}

// Check the actual APK, including when Gradle reuses a previous packaging task.
androidComponents.onVariants { variant ->
    val suffix = variant.name.replaceFirstChar { it.uppercase() }
    val apkDir = variant.artifacts.get(SingleArtifact.APK)
    val verifyRoms = tasks.register<Exec>("verify${suffix}BundledRoms") {
        inputs.dir(apkDir)
        val script = rootProject.file("scripts/verify_bundled_roms.py")
        commandLine("python3", "-B", script.absolutePath, apkDir.get().asFile.absolutePath)
    }
    tasks.configureEach {
        if (name == "assemble$suffix" || name == "install$suffix") dependsOn(verifyRoms)
    }
}

dependencies {
    // :app depends strictly on neutral engine APIs, the runtime facade, and pure domain modules.
    // Concrete engines (:engine:wayondroid), guest HAL compilation (:engine:guest-hals), and
    // Android host hardware drivers (:bridge:android) are fully encapsulated behind :engine:runtime.
    implementation(project(":engine:api"))
    implementation(project(":engine:runtime"))
    implementation(project(":core:instance-manager"))
    implementation(project(":core:image-manager"))
    implementation(project(":core:permission-manager"))

    implementation(libs.libadb)
    implementation(libs.conscrypt)
    implementation(libs.core.ktx)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.ktx)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.coroutines.android)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)

    debugImplementation(libs.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
}
