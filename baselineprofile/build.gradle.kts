// Generator Baseline Profile + startup macrobenchmark pro :app.
//
// Pregenerovani profilu (pripojene zarizeni nebo emulator, Android 9+, idealne API 33+):
//   ./gradlew :app:generateBaselineProfile
// Vystup se ulozi do app/src/release/generated/baselineProfiles/ a commitne se.
//
// Mereni studeneho startu (bez profilu vs. s profilem):
//   ./gradlew :baselineprofile:connectedBenchmarkReleaseAndroidTest

plugins {
    id("com.android.test")
    id("androidx.baselineprofile") version "1.5.0"
}

android {
    namespace = "app.pulse4.baselineprofile"
    compileSdk = 37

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
    implementation("androidx.test.ext:junit:1.2.1")
    implementation("androidx.test:runner:1.6.2")
    implementation("androidx.test.uiautomator:uiautomator:2.3.0")
    implementation("androidx.benchmark:benchmark-macro-junit4:1.5.0")
}
