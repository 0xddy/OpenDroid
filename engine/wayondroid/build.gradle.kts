import java.io.File

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

fun readWayondroidCommit(submoduleDir: File): String {
    if (!submoduleDir.exists()) return "unknown"
    return runCatching {
        val proc = ProcessBuilder("git", "-C", submoduleDir.absolutePath, "rev-parse", "HEAD")
            .redirectErrorStream(true)
            .start()
        val output = proc.inputStream.bufferedReader().readText().trim()
        if (proc.waitFor() == 0 && output.matches(Regex("^[0-9a-f]{40}$"))) output else "unknown"
    }.getOrDefault("unknown")
}

val wayondroidSubmoduleDir = rootProject.file("third_party/wayondroid")
val wayondroidCommit = readWayondroidCommit(wayondroidSubmoduleDir)
val wayondroidCommitShort = if (wayondroidCommit.length >= 7) wayondroidCommit.substring(0, 7) else wayondroidCommit

val requiredNativeLibLines = file("required-native-libs.txt").readLines()
    .map { it.trim() }
    .filter { it.isNotEmpty() && !it.startsWith("#") }
val requiredCoreLibsCsv = requiredNativeLibLines
    .filter { it.startsWith("core:") }
    .joinToString(",") { it.removePrefix("core:") }
val requiredGpuLibsCsv = requiredNativeLibLines
    .filter { it.startsWith("gpu:") }
    .joinToString(",") { it.removePrefix("gpu:") }

val stagedWayondroidDir = layout.buildDirectory.dir("staged-wayondroid")
val generatedJniLibsDir = layout.buildDirectory.dir("generated/wayondroidJniLibs")
val tawcrootObjDir = layout.buildDirectory.dir("intermediates/wayondroid-tawcroot-obj")
val targetAbis = listOf("arm64-v8a")

val stageWayondroidSources = tasks.register<Sync>("stageWayondroidSources") {
    description = "Copies selected Wayondroid sources from the locked submodule into build/ without modifying third_party/wayondroid."
    from(wayondroidSubmoduleDir) {
        include("app/src/main/cpp/**")
        exclude("app/src/main/cpp/tests/**")
        include("tawcroot/src/**")
        include("tawcroot/include/**")
        include("tawcroot/binderd/**")
        include("rom/hwc/**")
        include("deps/deps.list")
    }
    into(stagedWayondroidDir)
    doFirst {
        if (!File(wayondroidSubmoduleDir, "app/src/main/cpp/CMakeLists.txt").isFile) {
            throw GradleException(
                "Wayondroid submodule is missing at ${wayondroidSubmoduleDir.absolutePath}. " +
                    "Run: git submodule update --init --recursive --checkout",
            )
        }
    }
}

android {
    namespace = "io.opendroid.engine.wayondroid"
    compileSdk = 36
    ndkVersion = "27.3.13750724"

    defaultConfig {
        minSdk = 29
        consumerProguardFiles("consumer-rules.pro")

        buildConfigField("String", "WAYONDROID_COMMIT", "\"$wayondroidCommit\"")
        buildConfigField("String", "WAYONDROID_COMMIT_SHORT", "\"$wayondroidCommitShort\"")
        buildConfigField("String", "ADAPTER_VERSION", "\"0.1.0-dev\"")
        buildConfigField("String", "REQUIRED_CORE_LIBS", "\"$requiredCoreLibsCsv\"")
        buildConfigField("String", "REQUIRED_GPU_LIBS", "\"$requiredGpuLibsCsv\"")

        ndk {
            abiFilters += targetAbis
        }

        externalNativeBuild {
            cmake {
                cFlags += listOf("-O2")
                cppFlags += listOf("-O2", "-std=c++17", "-Wall", "-Wextra", "-Wpedantic")
                arguments += listOf(
                    "-DANDROID_STL=c++_static",
                    "-DANDROID_PLATFORM=android-29",
                    "-DWAYONDROID_STAGED_DIR=${stagedWayondroidDir.get().asFile.absolutePath}",
                )
            }
        }
    }

    sourceSets {
        getByName("main") {
            jniLibs.srcDir(generatedJniLibsDir)
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    testOptions {
        unitTests {
            isReturnDefaultValues = true
        }
    }
}

val ndkDirectoryProvider = androidComponents.sdkComponents.ndkDirectory

val buildWayondroidTawcroot = tasks.register<Exec>("buildWayondroidTawcroot") {
    description = "Cross-compiles libtawcroot.so and libbinderd.so from the staged Wayondroid copy."
    dependsOn(stageWayondroidSources)
    val scriptFile = rootProject.file("scripts/build_tawcroot.py")
    inputs.file(scriptFile)
    inputs.property("ndkVersion", android.ndkVersion)
    inputs.property("targetAbis", targetAbis.joinToString(","))
    inputs.property("wayondroidCommit", wayondroidCommit)
    inputs.dir(stagedWayondroidDir.map { it.dir("tawcroot/src") })
    inputs.dir(stagedWayondroidDir.map { it.dir("tawcroot/include") })
    inputs.dir(stagedWayondroidDir.map { it.dir("tawcroot/binderd") })
    outputs.dir(generatedJniLibsDir)

    doFirst {
        val ndkDir = ndkDirectoryProvider.get().asFile
        commandLine(
            listOf(
                "python3",
                scriptFile.absolutePath,
                "--staged-dir",
                stagedWayondroidDir.get().asFile.absolutePath,
                "--ndk-dir",
                ndkDir.absolutePath,
                "--obj-dir",
                tawcrootObjDir.get().asFile.absolutePath,
                "--out-dir",
                generatedJniLibsDir.get().asFile.absolutePath,
                "--abis",
            ) + targetAbis,
        )
    }
}

tasks.configureEach {
    if (name.startsWith("configureCMake") || name.startsWith("buildCMake")) {
        dependsOn(stageWayondroidSources)
    }
    if (name.startsWith("merge") && name.endsWith("JniLibFolders")) {
        dependsOn(buildWayondroidTawcroot)
    }
}

tasks.named("preBuild") {
    dependsOn(stageWayondroidSources, buildWayondroidTawcroot)
}

dependencies {
    api(project(":engine:api"))
    implementation(libs.coroutines.core)
    implementation(libs.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
}

// Every host variant ships the Vulkan bridge. The property only relocates its inputs.
run {
    val defaultCache = providers.environmentVariable("OPENDROID_ADDONS_CACHE")
        .orElse("${System.getProperty("user.home")}/AndroidDev/addons-cache")
    val cache = rootProject.file(providers.gradleProperty("opendroid.gpuCache")
        .orElse(defaultCache.map { "$it/gpu" }).get())
    val output = layout.buildDirectory.dir("generated/gfxstreamJni")
    val buildGpu = tasks.register<Exec>("buildWayondroidGfxstream") {
        val script = rootProject.file("scripts/build_gfxstream.py")
        inputs.files(script, cache.resolve("gfxstream.tgz"))
        inputs.file(cache.resolve("rutabaga_gfx.tgz"))
        inputs.dir(wayondroidSubmoduleDir.resolve("deps/rutabaga-patches/rutabaga_gfx"))
        inputs.file(wayondroidSubmoduleDir.resolve("app/src/main/cpp/utils/completion_port.h"))
        inputs.files(fileTree(wayondroidSubmoduleDir.resolve("gpu/kumquat")) {
            include("src/**", "Cargo.toml", "Cargo.lock", "build.rs")
        })
        inputs.dir(wayondroidSubmoduleDir.resolve("deps/gfxstream-patches/gfxstream"))
        inputs.file(wayondroidSubmoduleDir.resolve("gpu/asg_progress.h"))
        inputs.file(wayondroidSubmoduleDir.resolve("gpu/fence_status.h"))
        inputs.property("ndkVersion", android.ndkVersion)
        outputs.dir(output)
        doFirst {
            commandLine("python3", script, "--ndk-dir", ndkDirectoryProvider.get().asFile,
                "--cache", cache, "--out", output.get().dir("arm64-v8a").asFile)
        }
    }
    val guestOutput = layout.buildDirectory.dir("generated/guestVulkanJni")
    val buildGuest = tasks.register<Exec>("buildWayondroidGuestVulkan") {
        val script = rootProject.file("scripts/build_guest_vulkan.py")
        inputs.files(script, rootProject.file("scripts/build_gfxstream.py"),
            wayondroidSubmoduleDir.resolve("scripts/gpu/build-mesa-gfxstream-android.sh"),
            wayondroidSubmoduleDir.resolve("scripts/gpu/build-guest-gles-android.sh"),
            cache.resolve("gfxstream.tgz"), cache.resolve("mesa-25.3.6.tar.xz"),
            cache.resolve("libdrm-2.4.123.tar.xz"))
        inputs.dir(wayondroidSubmoduleDir.resolve("deps/mesa-patches"))
        inputs.dir(wayondroidSubmoduleDir.resolve("deps/gfxstream-patches/guest-gles"))
        inputs.file(wayondroidSubmoduleDir.resolve("gpu/asg_progress.h"))
        inputs.file(wayondroidSubmoduleDir.resolve("gpu/fence_status.h"))
        inputs.property("ndkVersion", android.ndkVersion)
        outputs.dir(guestOutput)
        doFirst {
            commandLine("python3", "-B", script, "--ndk-dir", ndkDirectoryProvider.get().asFile,
                "--cache", cache, "--out", guestOutput.get().dir("arm64-v8a").asFile)
        }
    }
    android.sourceSets.getByName("main").jniLibs.srcDirs(output, guestOutput)
    tasks.configureEach {
        if (name.startsWith("merge") && name.endsWith("JniLibFolders")) dependsOn(buildGpu, buildGuest)
    }
}
