plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "com.example.mcstatus"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.example.mcstatus"
        minSdk = 24
        targetSdk = 34
        // Raise versionCode for every new version: Android only installs an update over the
        // old app when the number is the same or higher.
        versionCode = 33
        versionName = "2.4.4"
    }
    // Every build must be signed with the SAME key, or Android refuses to install it over the
    // old version (you'd have to uninstall and lose data). The "Build APK" workflow supplies the
    // key from the KEYSTORE_BASE64 / KEYSTORE_PASSWORD repository secrets. See README.
    signingConfigs {
        getByName("debug") {
            val ks = System.getenv("MC_KEYSTORE_PATH")
            if (!ks.isNullOrBlank()) {
                storeFile = file(ks)
                storeType = "pkcs12"
                storePassword = System.getenv("MC_KEYSTORE_PASSWORD")
                keyAlias = "mcstatus"
                keyPassword = System.getenv("MC_KEYSTORE_PASSWORD")
            }
        }
    }
    buildTypes {
        // The app ships as the "debug" build (signed with our own key above). Turning off the
        // debuggable flag lets Android run it at full speed, so animations hold a steady frame rate.
        getByName("debug") { isDebuggable = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
}
dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
