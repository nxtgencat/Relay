buildscript {
    dependencies {
        // AGP 9.5 built-in Kotlin defaults KGP to 2.2.10; pin 2.5.0 (META stack)
        // for every module. See SPIKES.md + https://developer.android.com/build/migrate-to-built-in-kotlin#kgp-version
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.5.0")
    }
}

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.room3) apply false
}
