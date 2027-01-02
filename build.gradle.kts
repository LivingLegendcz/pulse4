plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.test) apply false
    alias(libs.plugins.baselineprofile) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.ksp) apply false
    // Pokryti testy (bod 45 analyzy): souhrnny report `./gradlew koverHtmlReportCi koverXmlReportCi`.
    alias(libs.plugins.kover)
    // Staticka analyza s baseline: nove nalezy failuji, stare jsou v config/detekt/baseline-*.xml.
    alias(libs.plugins.detekt) apply false
}

// Ciste JVM moduly, ktere se meri do souhrnneho coverage reportu.
val jvmModules = listOf(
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

dependencies {
    jvmModules.forEach { kover(project(it)) }
    // Modul aplikace (I-09): orchestrace, služby a UI logika, dosud mimo měření.
    kover(project(":app"))
}

// Souhrn pokrytí se počítá z jediné varianty na modul: `./gradlew koverXmlReportCi koverHtmlReportCi`. Úkoly bez
// přípony by kvůli měření přeložily :app ve všech variantách (debug a tři release), tedy čtyřikrát místo jednou.
kover {
    currentProject { createVariant("ci") {} }
    reports {
        filters {
            excludes {
                // Generovaný kód, který by jen zkresloval procenta: prostředky, Room, KSP a Compose.
                classes(
                    "app.pulse4.android.R",
                    "app.pulse4.android.R$*",
                    "app.pulse4.android.BuildConfig",
                    "*_Impl",
                    "*_Impl$*",
                    "*ComposableSingletons$*",
                )
            }
        }
    }
}

subprojects {
    // detekt pro vsechny Kotlin moduly vcetne :app; baseline drzi stavajici nalezy.
    plugins.withId("org.jetbrains.kotlin.jvm") { applyDetekt() }
    plugins.withId("com.android.application") { applyDetekt() }

    plugins.withId("org.jetbrains.kotlin.jvm") {
        apply(plugin = "org.jetbrains.kotlinx.kover")
        extensions.configure<kotlinx.kover.gradle.plugin.dsl.KoverProjectExtension> {
            currentProject { createVariant("ci") { add("jvm") } }
        }
        extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension> {
            compilerOptions {
                jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
                allWarningsAsErrors.set(true)
            }
        }
        tasks.withType<JavaCompile>().configureEach { options.release.set(17) }
        tasks.withType<Test>().configureEach { useJUnitPlatform() }
        dependencies {
            "testImplementation"(kotlin("test"))
            // Virtualni cas misto Thread.sleep v testech (bod 47 analyzy).
            "testImplementation"(rootProject.libs.coroutines.test)
        }
    }
}

fun Project.applyDetekt() {
    apply(plugin = "dev.detekt")
    extensions.configure<dev.detekt.gradle.extensions.DetektExtension> {
        buildUponDefaultConfig.set(true)
        parallel.set(true)
        config.setFrom(rootProject.file("config/detekt/detekt.yml"))
        baseline.set(rootProject.file("config/detekt/baseline-${project.name}.xml"))
        // :app se paralelne velmi meni (refaktor, lokalizace); zatim jen report, JVM moduly blokuji.
        ignoreFailures.set(project.path == ":app")
    }
}
