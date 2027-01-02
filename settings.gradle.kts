
 // Android aplikace se zahrne jen tehdy,
 // je-li k dispozici Android SDK.
val hasAndroidSdk =
    System.getenv("ANDROID_HOME") != null ||
    System.getenv("ANDROID_SDK_ROOT") != null ||
    file("local.properties").let {
        it.exists() &&
        it.readText().contains("sdk.dir")
    }

pluginManagement {

    val android =
        System.getenv("ANDROID_HOME") != null ||
        System.getenv("ANDROID_SDK_ROOT") != null ||
        file("local.properties").let {
            it.exists() &&
            it.readText().contains("sdk.dir")
        }

    repositories {
        gradlePluginPortal()

        if (android) {
            google()
        }

        mavenCentral()
    }
}

dependencyResolutionManagement {

    repositories {
        mavenCentral()

        if (hasAndroidSdk) {
            google()
            // Jen knihovna Polaru, jinde ji nevydává; otisk hlídá verification-metadata.xml.
            exclusiveContent {
                forRepository { maven("https://jitpack.io") }
                filter { includeModule("com.github.polarofficial", "polar-ble-sdk") }
            }
        }
    }
}

rootProject.name = "pulse4"

// Ciste JVM moduly:
// sestavitelne a testovatelne bez Android SDK.
include(
    ":domain",
    ":analytics",
    ":sharing-policy",
    ":sync-protocol",
    ":rns-core",
    ":provider-router",
    ":connector-garmin-personal",
    ":connector-withings",
    ":connector-coros",
    ":brand-watch",
    ":training",
    ":fit-import",
    ":garmin-ble",
    ":suunto-ble",
    ":backup",
    ":ui-logic",
    ":physio",
)

// Android aplikaci zahrneme pouze,
// pokud je dostupne Android SDK.
if (hasAndroidSdk) {
    include(":app")
    // Generator Baseline Profile a startup macrobenchmark (bezi jen na zarizeni/emulatoru).
    include(":baselineprofile")
}
