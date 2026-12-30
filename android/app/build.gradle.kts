plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// Self-update feed URL (direct flavor only, M6 Task 3): -Prelay.feedUrl,
// default "" (updater disabled, Settings row hidden). Escaped for the
// generated BuildConfig string literal.
val relayFeedUrl: String =
    ((project.findProperty("relay.feedUrl") as String?) ?: "")
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")

// Release signing (M6 Task 2, ADR-007): env-driven only. The release
// signing config is created ONLY when all four RELAY_KEYSTORE_* vars are
// set and non-blank; otherwise release builds are unsigned and a warning
// is printed. Never commit a keystore or passwords.
val relayKeystorePath = System.getenv("RELAY_KEYSTORE_PATH")
val relayKeystorePassword = System.getenv("RELAY_KEYSTORE_PASSWORD")
val relayKeyAlias = System.getenv("RELAY_KEY_ALIAS")
val relayKeyPassword = System.getenv("RELAY_KEY_PASSWORD")
val relayHasSigning =
    listOf(relayKeystorePath, relayKeystorePassword, relayKeyAlias, relayKeyPassword)
        .all { !it.isNullOrBlank() }
if (!relayHasSigning) {
    logger.warn("release unsigned: set RELAY_KEYSTORE_* env to sign")
}

android {
    namespace = "app.relay.sms"
    // API 37 family: Compose 1.13.1 (BOM 2026.12.00) AARs require >= 37.1.
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "app.relay.sms"
        minSdk = 24
        targetSdk = 37
        // Versions come from -PversionCode/-PversionName gradle properties
        // only; defaults 1 / "0.1.0" below. No timestamps or git hashes are
        // baked in (reproducible builds). NOTE: server/scripts/gen-feed.sh
        // extracts the fallback default from the elvis `?: <n>` on the
        // versionCode line below -- keep the two in sync.
        versionCode = (project.findProperty("versionCode") as String?)?.toIntOrNull() ?: 1
        versionName = (project.findProperty("versionName") as String?) ?: "0.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    flavorDimensions += "channel"
    productFlavors {
        create("direct") {
            dimension = "channel"
            buildConfigField("String", "FEED_URL", "\"$relayFeedUrl\"")
        }
        create("fdroid") {
            dimension = "channel"
        }
    }

    // Created ONLY when RELAY_KEYSTORE_* env is fully set (see top of
    // file); otherwise release APKs are unsigned (and a warning printed).
    signingConfigs {
        if (relayHasSigning) {
            create("release") {
                storeFile = file(relayKeystorePath!!)
                storePassword = relayKeystorePassword
                keyAlias = relayKeyAlias
                keyPassword = relayKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            if (relayHasSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }
}


dependencies {
    implementation(project(":core"))
    implementation(project(":data"))
    implementation(project(":telephony"))
    implementation(project(":connection"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.zxing.core)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.turbine)
    testImplementation(libs.androidx.datastore.preferences)

    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.espresso.core)
    // Instrumented smoke (M3 Task 5) compiles against the same Room3 /
    // serialization APIs the app uses at runtime (own :data/:core classes).
    androidTestImplementation(libs.androidx.room3.runtime)
    androidTestImplementation(libs.androidx.sqlite.framework)
    androidTestImplementation(libs.kotlinx.serialization.json)
    androidTestImplementation(libs.kotlinx.coroutines.android)
    // RelayE2eTest (M4 Task 5) drives the host server over raw OkHttp.
    androidTestImplementation(libs.okhttp)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
