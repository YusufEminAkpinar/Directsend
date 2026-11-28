import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) {
        file.inputStream().use { load(it) }
    }
}

fun localProp(key: String, default: String): String =
    localProps.getProperty(key)?.takeIf { it.isNotBlank() } ?: default

android {
    namespace = "com.directsend.transfer"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.directsend.transfer"
        minSdk = 24
        targetSdk = 36
        versionCode = 4
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        manifestPlaceholders["admobAppId"] = localProp(
            "ADMOB_APP_ID",
            "ca-app-pub-3940256099942544~3347511713"
        )
        buildConfigField(
            "String",
            "ADMOB_BANNER_AD_UNIT_ID",
            "\"${localProp("ADMOB_BANNER_AD_UNIT_ID", "ca-app-pub-3940256099942544/6300978111")}\""
        )
        buildConfigField(
            "String",
            "ADMOB_INTERSTITIAL_AD_UNIT_ID",
            "\"${localProp("ADMOB_INTERSTITIAL_AD_UNIT_ID", "ca-app-pub-3940256099942544/1033173712")}\""
        )
        buildConfigField(
            "String",
            "VPS_RELAY_IP",
            "\"${localProp("VPS_RELAY_IP", "127.0.0.1")}\""
        )
        buildConfigField(
            "String",
            "VPS_RELAY_PORT",
            "\"${localProp("VPS_RELAY_PORT", "47294")}\""
        )
    }

    buildTypes {
        debug {
            buildConfigField("Boolean", "USE_TEST_ADS", "true")
            buildConfigField("Boolean", "SHOW_DEBUG_PREMIUM_TOGGLE", "true")
            ndk {
                debugSymbolLevel = "SYMBOL_TABLE"
            }
        }
        release {
            buildConfigField("Boolean", "USE_TEST_ADS", "false")
            buildConfigField("Boolean", "SHOW_DEBUG_PREMIUM_TOGGLE", "false")
            ndk {
                debugSymbolLevel = "SYMBOL_TABLE"
            }
            optimization {
                enable = false
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.documentfile)
    implementation(libs.commonsCompress)
    implementation(libs.play.services.ads)
    implementation(libs.play.billing.ktx)
    implementation(libs.zxing.core)
    implementation(libs.code.scanner)
    implementation(libs.bouncycastle)
    implementation("androidx.camera:camera-core:1.4.1")
    implementation("androidx.camera:camera-camera2:1.4.1")
    implementation("androidx.camera:camera-lifecycle:1.4.1")
    implementation("androidx.camera:camera-view:1.4.1")
    implementation("com.google.mlkit:barcode-scanning:17.3.0")
    testImplementation(libs.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
