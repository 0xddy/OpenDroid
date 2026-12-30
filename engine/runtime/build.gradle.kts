plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "io.opendroid.runtime"
    compileSdk = 36

    defaultConfig {
        minSdk = 29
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

dependencies {
    api(project(":engine:api"))
    api(project(":core:image-manager"))
    api(project(":core:permission-manager"))
    api(project(":core:instance-manager"))

    // Engine backend, zero-fingerprint guest HALs, and Android hardware bridge stay encapsulated here
    // so :app never depends directly on concrete engine or host hardware driver implementations.
    implementation(project(":engine:wayondroid"))
    implementation(project(":engine:guest-hals"))
    implementation(project(":bridge:android"))

    implementation(libs.core.ktx)
    implementation(libs.coroutines.core)
    implementation(libs.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
}
