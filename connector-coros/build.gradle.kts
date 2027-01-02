plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

// Účet Coros přes oficiální samoobslužné rozhraní (MCP, OAuth 2.0). Čistý JVM modul; síť a úložiště dodává :app.
dependencies {
    api(project(":brand-watch"))
    api(libs.coroutines.core)
    implementation(libs.serialization.json)
    implementation(project(":training"))
}
