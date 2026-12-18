import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "com.example.mcstatus"
    compileSdk = 36
    defaultConfig {
        // The Play Store ID. It can never change once the app is on Google Play.
        // (namespace above stays com.example.mcstatus: it only names the code package, users never see it.)
        applicationId = "com.drayof.blockpulse"
        minSdk = 24
        // Google Play needs Android 16 (API 36) for new apps and updates since 31 Aug 2026.
        targetSdk = 36
        // Raise versionCode for every new version: Android only installs an update over the
        // old app when the number is the same or higher.
        versionCode = 36
        versionName = "2.5.1"
    }
    // Every build must be signed with the SAME key, or Android refuses to install it over the
    // old version (you'd have to uninstall and lose data). The "Build APK" workflow supplies the
    // key from the KEYSTORE_BASE64 / KEYSTORE_PASSWORD repository secrets. See README.
    // The same key also signs the Play Store bundle (.aab): Google calls it the "upload key".
    signingConfigs {
        val ks = System.getenv("MC_KEYSTORE_PATH")
        fun com.android.build.api.dsl.ApkSigningConfig.useOurKey() {
            storeFile = file(ks!!)
            storeType = "pkcs12"
            storePassword = System.getenv("MC_KEYSTORE_PASSWORD")
            keyAlias = "mcstatus"
            keyPassword = System.getenv("MC_KEYSTORE_PASSWORD")
        }
        getByName("debug") { if (!ks.isNullOrBlank()) useOurKey() }
        create("upload") { if (!ks.isNullOrBlank()) useOurKey() }
    }
    buildTypes {
        // Local test builds. Not debuggable, so Android runs it at full speed (smooth animations).
        getByName("debug") { isDebuggable = false }
        // What ships: the Play Store bundle (bundleRelease) and the APK for sideloading (assembleRelease).
        // No code shrinking, so nothing that's looked up by name (JSON keys, Compose) can break.
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("upload")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true; buildConfig = true }
}
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }
dependencies {
    // Google Play Billing: the monthly cloud subscription.
    implementation("com.android.billingclient:billing:9.2.1")
    implementation(platform("androidx.compose:compose-bom:2024.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
