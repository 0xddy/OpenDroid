plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

val generatedGuestAssetsDir = layout.buildDirectory.dir("generated/guestAssets")

android {
    namespace = "io.opendroid.guest"
    compileSdk = 36
    ndkVersion = "27.3.13750724"

    defaultConfig {
        minSdk = 29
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

    testOptions {
        unitTests {
            isReturnDefaultValues = true
        }
    }
}

val ndkDirectoryProvider = androidComponents.sdkComponents.ndkDirectory
val sdkDirectoryProvider = androidComponents.sdkComponents.sdkDirectory

val buildGuestHals = tasks.register<Exec>("buildGuestHals") {
    description = "Builds guest ARM64 HALs, su and the LineageOS resource overlay."
    val scriptFile = rootProject.file("scripts/build_guest_hals.sh")
    inputs.file(scriptFile)
    inputs.dir(rootProject.file("guest"))
    inputs.file(rootProject.file("third_party/wayondroid/app/src/main/cpp/utils/completion_port.h"))
    inputs.property("ndkVersion", android.ndkVersion)
    outputs.dir(generatedGuestAssetsDir)

    doFirst {
        val outGuestDir = generatedGuestAssetsDir.get().dir("guest").asFile
        outGuestDir.mkdirs()
        environment("ANDROID_HOME", sdkDirectoryProvider.get().asFile.absolutePath)
        environment("ANDROID_NDK_HOME", ndkDirectoryProvider.get().asFile.absolutePath)
        commandLine(
            "bash",
            scriptFile.absolutePath,
            "--out-dir",
            outGuestDir.absolutePath,
        )
    }
}

tasks.configureEach {
    if (name.startsWith("package") && name.endsWith("Assets")) {
        dependsOn(buildGuestHals)
    }
    if (name.startsWith("merge") && name.endsWith("Assets")) {
        dependsOn(buildGuestHals)
    }
}

tasks.named("preBuild") {
    dependsOn(buildGuestHals)
}

dependencies {
    api(project(":engine:api"))
    implementation(project(":core:image-manager"))

    testImplementation(libs.junit)
}
