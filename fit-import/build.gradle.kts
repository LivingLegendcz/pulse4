plugins { alias(libs.plugins.kotlin.jvm) }

dependencies {
    api(project(":domain"))
    implementation(project(":analytics"))
    // Oficiální Garmin FIT SDK, verze uzamčená.
    implementation(libs.garmin.fit)
}
