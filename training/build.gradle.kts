plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":domain"))
    api(project(":sharing-policy"))
    api(project(":sync-protocol"))
    api(project(":provider-router"))
    // Soubory pro hodinky čte v testech oficiální FIT SDK, ne vlastní kód.
    testImplementation(libs.garmin.fit)
}
