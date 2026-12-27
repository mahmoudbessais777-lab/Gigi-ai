plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.bestiati.app"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.bestiati.app"
        minSdk = 24
        targetSdk = 36
        versionCode = 12
        versionName = "1.11"
    }
    signingConfigs {
        val storePath = System.getenv("GIGI_KEYSTORE_PATH")
        val storePasswordValue = System.getenv("GIGI_KEYSTORE_PASSWORD")
        val keyAliasValue = System.getenv("GIGI_KEY_ALIAS")
        val keyPasswordValue = System.getenv("GIGI_KEY_PASSWORD")
        if (!storePath.isNullOrBlank() && !storePasswordValue.isNullOrBlank() &&
            !keyAliasValue.isNullOrBlank() && !keyPasswordValue.isNullOrBlank()) {
            create("stableRelease") {
                storeFile = file(storePath)
                storePassword = storePasswordValue
                keyAlias = keyAliasValue
                keyPassword = keyPasswordValue
            }
        }
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            val hasStableKey = !System.getenv("GIGI_KEYSTORE_PATH").isNullOrBlank() &&
                !System.getenv("GIGI_KEYSTORE_PASSWORD").isNullOrBlank() &&
                !System.getenv("GIGI_KEY_ALIAS").isNullOrBlank() &&
                !System.getenv("GIGI_KEY_PASSWORD").isNullOrBlank()
            if (hasStableKey) signingConfig = signingConfigs.getByName("stableRelease")
        }
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    kotlinOptions { jvmTarget = "21" }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.09.00"))
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("io.github.sceneview:sceneview:4.34.0")
}
