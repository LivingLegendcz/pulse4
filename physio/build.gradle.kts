plugins { alias(libs.plugins.kotlin.jvm) }

// Čistě JVM fyziologické výpočty (BLE Heart Rate profil, HRV z RR intervalů).
// Bez Android závislostí, aby šly testovat na JVM a sdílet s budoucím Wear OS modulem.
dependencies {
    api(project(":domain"))
}
