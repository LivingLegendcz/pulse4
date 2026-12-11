plugins {
    id("com.android.application") version "9.5.3" apply false
    kotlin("jvm") version "2.4.21" apply false
    kotlin("plugin.serialization") version "2.4.21" apply false
    id("com.google.devtools.ksp") version "2.3.15" apply false
    // Pokryti testy (bod 45 analyzy): souhrnny report `./gradlew koverHtmlReport koverXmlReport`.
    id("org.jetbrains.kotlinx.kover") version "0.9.11"
    // Staticka analyza s baseline: nove nalezy failuji, stare jsou v config/detekt/baseline-*.xml.
    id("dev.detekt") version "2.0.0-alpha.8" apply false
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
    ":training",
    ":fit-import",
    ":backup",
    ":ui-logic",
)

dependencies {
    jvmModules.forEach { kover(project(it)) }
}

subprojects {
    // detekt pro vsechny Kotlin moduly vcetne :app; baseline drzi stavajici nalezy.
    plugins.withId("org.jetbrains.kotlin.jvm") { applyDetekt() }
    plugins.withId("com.android.application") { applyDetekt() }

    plugins.withId("org.jetbrains.kotlin.jvm") {
        apply(plugin = "org.jetbrains.kotlinx.kover")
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
            "testImplementation"("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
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
