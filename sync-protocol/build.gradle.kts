plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":domain"))
    api(project(":sharing-policy"))
    implementation(libs.bouncycastle.prov)
}
