plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":domain"))
    api(project(":analytics"))
    api(project(":sharing-policy"))
    api(project(":sync-protocol"))
    api(project(":provider-router"))
    api(project(":training"))
    // Místní čtení a tvorba QR kódů (párování, konfigurace uzlu); knihovnu už používá aplikace.
    implementation(libs.zxing.core)
}

// PrivacyDocsConsistencyTest čte dokumenty a zdrojáky ostatních modulů; bez těchto vstupů by Gradle test
// po změně dokumentu nebo kódu jiného modulu považoval za aktuální.
tasks.test {
    inputs.dir(rootProject.file("docs")).withPropertyName("privacyDocs").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(rootProject.file("README.md"), rootProject.file("app/build.gradle.kts")).withPropertyName("privacyDocsExtra")
    inputs.files(
        rootProject.fileTree(rootProject.projectDir) {
            include("*/src/main/**/*.kt", "*/src/main/**/*.xml", "*/src/main/**/*.json")
        },
    ).withPropertyName("hostLiteralSources").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.property("updateDocs", providers.environmentVariable("PULSE4_UPDATE_DOCS").orElse(""))
}
