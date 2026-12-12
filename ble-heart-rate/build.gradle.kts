plugins { alias(libs.plugins.kotlin.jvm) }

// Standardní Bluetooth Heart Rate Profile (0x180D): tep a RR intervaly z hrudních pásů a hodinek v režimu
// „vysílat tep“, výpočet HRV pro ranní měření. Otevřený standard Bluetooth SIG, žádný převzatý kód.
dependencies {
    api(project(":domain"))
}
