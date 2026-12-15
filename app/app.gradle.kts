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
        versionCode = 25
        versionName = "2.4"
    }
    // Two builds from the same code:
    //   dev    = the owner's app: own tracker address + token, makes invite codes, up to 6 servers.
    //   public = for everyone else: joins the shared tracker with a one-time invite code, up to 2 servers.
    // Neither APK holds a secret. Making codes needs the owner's tracker token, typed into the dev
    // app at runtime and checked by the Worker, so taking an APK apart gives nobody that power.
    // Same applicationId and key, so either one installs over the current app without losing data.
    flavorDimensions += "build"
    productFlavors {
        create("dev") {
            dimension = "build"
            versionNameSuffix = "-dev"
            buildConfigField("boolean", "DEV", "true")
            buildConfigField("int", "MAX_SERVERS", "6")
            manifestPlaceholders["appLabel"] = "MC Status Dev"
        }
        create("public") {
            dimension = "build"
            buildConfigField("boolean", "DEV", "false")
            buildConfigField("int", "MAX_SERVERS", "2")
            manifestPlaceholders["appLabel"] = "MC Status"
        }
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
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
