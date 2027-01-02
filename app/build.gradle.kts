
import java.util.Properties

// Android aplikace Pulse4.
// Release build pro Google Play s podporou podepisovani
// a nativnich debug symbolu.

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    // Baseline Profile: AOT kompilace kriticke cesty (start, hlavni taby) uz pri instalaci.
    alias(libs.plugins.baselineprofile)
    // Pokrytí testy i pro modul aplikace (I-09); souhrnný report skládá kořenový build.
    alias(libs.plugins.kover)
}

android {
    namespace = "app.pulse4.android"
    // 37.1: vyžaduje Compose 1.13 a Coil 3.7.
    compileSdk { version = release(37) { minorApiLevel = 1 } }

    defaultConfig {
        applicationId = "app.pulse4"

        // Android 9+
        minSdk = 28
        targetSdk = 36
        testInstrumentationRunner = "app.pulse4.android.Pulse4TestRunner"

        // Google Play vyzaduje pro kazde nove vydani
        // vyssi versionCode nez u predchoziho vydani.
        versionCode = 2030
        versionName = "0.2.30"

        // Podporovane architektury.
        ndk {
            abiFilters += listOf(
                "arm64-v8a",
                "x86_64"
            )
        }
    }

    signingConfigs {
        // Debug signing.
        val rootKeystore = file("${rootDir}/debug.keystore")
        val homeKeystore = file(
            "${System.getProperty("user.home")}/.android/debug.keystore"
        )

        val chosenKeystore = if (rootKeystore.exists()) {
            rootKeystore
        } else {
            homeKeystore
        }

        if (chosenKeystore.exists()) {
            create("debugConfig") {
                storeFile = chosenKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }

        // Release signing:
        // local.properties nebo GitHub Actions environment PULSE4_*.
        val localProps = Properties().apply {
            val f = rootProject.file("local.properties")

            if (f.exists()) {
                f.inputStream().use { load(it) }
            }
        }

        fun secret(prop: String, env: String): String? {
            return localProps.getProperty(prop)
                ?.takeIf { it.isNotBlank() }
                ?: System.getenv(env)
                    ?.takeIf { it.isNotBlank() }
        }

        val releaseKeystore = file(
            secret(
                "release.storeFile",
                "PULSE4_STORE_FILE"
            ) ?: "${rootDir}/release.keystore"
        )

        val releaseStorePass = secret(
            "release.storePassword",
            "PULSE4_STORE_PASSWORD"
        )

        if (releaseKeystore.exists() && releaseStorePass != null) {
            create("releaseConfig") {
                storeFile = releaseKeystore
                storePassword = releaseStorePass

                keyAlias = secret(
                    "release.keyAlias",
                    "PULSE4_KEY_ALIAS"
                ) ?: "pulse4key"

                keyPassword = secret(
                    "release.keyPassword",
                    "PULSE4_KEY_PASSWORD"
                ) ?: releaseStorePass
            }
        }
    }

    buildTypes {
        debug {
            signingConfigs.findByName("debugConfig")?.let {
                signingConfig = it
            }
        }

        release {
            // Podepisovani pro Google Play.
            signingConfigs.findByName("releaseConfig")?.let {
                signingConfig = it
            }
            // Generovani Baseline Profilu v CI (bez release klice): nonMinifiedRelease/benchmark APK
            // se musi dat nainstalovat, proto je podepiseme debug klicem. Jen na vyslovne vyzadani.
            if (signingConfig == null && providers.gradleProperty("pulse4.signReleaseWithDebug").orNull == "true") {
                signingConfigs.findByName("debugConfig")?.let {
                    signingConfig = it
                }
            }

            // Optimalizace a obfuskace.
            isMinifyEnabled = true
            isShrinkResources = true

            proguardFiles(
                getDefaultProguardFile(
                    "proguard-android-optimize.txt"
                ),
                "proguard-rules.pro"
            )

            // Native Debug Symbols pro Google Play Console.
            // Pomahaji analyzovat nativni pady a ANR.
            // SYMBOL_TABLE ma mensi velikost nez FULL.
            ndk {
                debugSymbolLevel = "SYMBOL_TABLE"
            }
        }
    }

    // Jen jazyky, ktere aplikace podporuje (README v 6 jazycich); zbytek prekladu
    // z knihoven (AndroidX, Play services, MapLibre) se do APK/AAB nebali.
    androidResources {
        localeFilters += listOf("cs", "en", "de", "es", "fr", "zh")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    // Android Lint (bod 45 analyzy): chyby failuji build, reporty (HTML/XML/SARIF) se generuji vzdy.
    lint {
        abortOnError = true
        checkDependencies = false
    }

    // Nativni knihovny zustavaji v APK nekomprimovane.
    // 16KB page compatibility je nutne overit i u samotnych .so.
    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(
            org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
        )
    }
}

kover {
    // Měří se jen debug, na kterém běží testy; ostatní varianty se kvůli pokrytí nepřekládají.
    currentProject { createVariant("ci") { add("debug") } }
}

baselineProfile {
    // Profil se generuje rucne na zarizeni (./gradlew :app:generateBaselineProfile)
    // a commituje do src/release/generated/baselineProfiles; bezny build/CI ho negeneruje.
    automaticGenerationDuringBuild = false
    saveInSrc = true
    // Startup Profile -> R8 rozlozi DEX tak, aby startovni kod byl v primarnim DEX.
    dexLayoutOptimization = true
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

// OkHttp 5 je KMP knihovna: Android varianta čte public suffix list z assetů přes Context, který v JVM
// unit testech není („Platform applicationContext not initialized“ při parsování cookies v živém Garmin
// SSO testu). Unit testy běží na JVM, proto jim dáme JVM variantu, která list čte z classpath.
val okhttpVersion = libs.versions.okhttp.get()
configurations.matching { it.name.endsWith("UnitTestRuntimeClasspath") }.configureEach {
    resolutionStrategy.dependencySubstitution {
        substitute(module("com.squareup.okhttp3:okhttp"))
            .using(module("com.squareup.okhttp3:okhttp-jvm:$okhttpVersion"))
            .because("JVM unit testy nemají Android Context pro AssetPublicSuffixList")
    }
}

dependencies {
    // Interni moduly Pulse4.
    implementation(project(":domain"))
    implementation(project(":analytics"))
    implementation(project(":sharing-policy"))
    implementation(project(":sync-protocol"))
    implementation(project(":rns-core"))
    implementation(project(":provider-router"))
    implementation(project(":connector-garmin-personal"))
    implementation(project(":training"))
    implementation(project(":fit-import"))
    implementation(project(":backup"))
    implementation(project(":connector-withings"))
    implementation(project(":brand-watch"))
    implementation(project(":garmin-ble"))
    implementation(project(":connector-coros"))
    implementation(project(":suunto-ble"))
    implementation(project(":ui-logic"))
    implementation(project(":physio"))

    // Instalace Baseline Profile i mimo Google Play (sideload, internal testing).
    implementation(libs.profileinstaller)
    baselineProfile(project(":baselineprofile"))

    // Jetpack Compose.
    val compose = platform(libs.compose.bom)

    implementation(compose)

    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.core)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)

    implementation(libs.activity.compose)
    implementation(libs.fragment)
    implementation(libs.navigation.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel.compose)

    // Ilustrace: dekodovani na velikost layoutu + sdilena pametova cache
    // (misto plnych bitmap z painterResource pro kazdy vyskyt).
    implementation(libs.coil.compose)

    // Room a sifrovana databaze.
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    implementation(libs.sqlcipher.android)
    implementation(libs.sqlite.ktx)
    implementation(libs.bouncycastle.prov)

    // Background work, HTTP, Health Connect.
    implementation(libs.work.runtime.ktx)
    implementation(libs.okhttp)
    implementation(libs.health.connect)
    implementation(libs.coroutines.android)

    // MapLibre.
    implementation(libs.maplibre.android)

    // QR: tvorba a čtení jen v telefonu (ZXing), obraz z kamery přes CameraX; bez Google Play služeb a ML Kitu.
    implementation(libs.zxing.core)
    implementation(libs.polar.ble.sdk) // hodinky Polar; podmínky v assets/licenses/polar-ble-sdk.txt
    implementation(libs.protobuf.javalite) // tréninky vydává knihovna Polaru jako protobuf
    implementation(libs.camera.core)
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.view) {
        // PreviewView z AppCompat nic nepoužívá (třídy ani prostředky camera-view 1.5.3); závislost je jen historická.
        exclude(group = "androidx.appcompat")
    }
    implementation(libs.play.app.update)

    // Testy.
    testImplementation(kotlin("test-junit"))
    testImplementation(libs.junit4)
    testImplementation(libs.garmin.fit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.sqlite.jdbc)

    // Instrumentovane emulator testy.
    androidTestImplementation(compose)
    androidTestImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.room.testing)
}
