plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    implementation(libs.bouncycastle.prov)
    implementation(libs.commons.compress)
}
