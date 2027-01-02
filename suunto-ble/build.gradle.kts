plugins { alias(libs.plugins.kotlin.jvm) }

// Přímé čtení hodinek Suunto přes Bluetooth LE (bez aplikace Suunto, účtu a serveru).
// Čistý JVM modul: protokol, rozbor tréninků, spánku a denních dat; simulované hodinky jsou v testech.
dependencies {
    api(project(":domain"))
    api(libs.coroutines.core)
}
