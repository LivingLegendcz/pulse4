plugins { alias(libs.plugins.kotlin.jvm) }

// Přímé čtení Garmin hodinek přes vlastní BLE (bez Garmin Connect a cloudu).
// Čistý JVM modul: protokol (ML, GFDI, přenos souborů), simulátor hodinek a nástroje pro rozbor záznamu provozu.
// Android vrstva (BluetoothGatt, CompanionDeviceManager) je tenký adaptér v :app.
dependencies {
    api(project(":domain"))
    api(libs.coroutines.core)
    api(project(":fit-import"))
    // Testy skládají skutečné FIT soubory (monitoring, spánek, HRV, aktivita) přes oficiální FIT SDK.
    testImplementation(libs.garmin.fit)
}

// Rozbor záznamu provozu z telefonu: ./gradlew :garmin-ble:decodeCapture -Pcapture=/cesta/btsnoop_hci.log
tasks.register<JavaExec>("decodeCapture") {
    group = "garmin-ble"
    description = "Dekóduje btsnoop_hci.log nebo záznam pulse4 (.gfdilog) do čitelného výpisu GFDI zpráv."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("app.pulse4.garmin.ble.tools.CaptureDecoderCli")
    args = listOfNotNull(project.findProperty("capture")?.toString(), project.findProperty("out")?.toString())
}

// Inspekce FIT souboru z hodinek: ./gradlew :garmin-ble:inspectFit -Pfit=/cesta/soubor.fit
tasks.register<JavaExec>("inspectFit") {
    group = "garmin-ble"
    description = "Vypíše typy zpráv a nezdokumentovaná pole ve FIT souboru z Garmin hodinek."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("app.pulse4.garmin.ble.tools.FitInspectorCli")
    args = listOfNotNull(project.findProperty("fit")?.toString())
}
