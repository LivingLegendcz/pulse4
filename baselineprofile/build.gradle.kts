// Generator Baseline Profile + startup macrobenchmark pro :app.
//
// Pregenerovani profilu (pripojene zarizeni nebo emulator, Android 9+, idealne API 33+):
//   ./gradlew :app:generateBaselineProfile
// Vystup se ulozi do app/src/release/generated/baselineProfiles/ a commitne se.
//
// Mereni studeneho startu (bez profilu vs. s profilem):
//   ./gradlew :baselineprofile:connectedBenchmarkReleaseAndroidTest

plugins {
    alias(libs.plugins.android.test)
    alias(libs.plugins.baselineprofile)
}

android {
    namespace = "app.pulse4.baselineprofile"
    // 37.1: vyžaduje Compose 1.13 a Coil 3.7.
    compileSdk { version = release(37) { minorApiLevel = 1 } }

    defaultConfig {
        minSdk = 28
        targetSdk = 36
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    targetProjectPath = ":app"

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

baselineProfile {
    useConnectedDevices = true
}

dependencies {
    implementation(libs.androidx.test.ext.junit)
    implementation(libs.androidx.test.runner)
    implementation(libs.androidx.test.uiautomator)
    implementation(libs.androidx.benchmark.macro.junit4)
}
