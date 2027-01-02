plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

// Společná část hodinek dalších značek (Polar, Coros, Suunto): neutrální data, převod na řádky aplikace a rozhraní ovladače.
dependencies {
    api(project(":domain"))
    api(project(":connector-withings")) // skládání nocí a čtvrthodinových oken (HealthConnectDaily)
    api(libs.coroutines.core)
}
