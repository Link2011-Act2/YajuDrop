plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.trickuild)
}

android {
    namespace = "jp.linkserver.yajudrop"
    compileSdk { version = release(37) }

    defaultConfig {
        applicationId = "jp.linkserver.yajudrop"
        minSdk = 29
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0-IntDev"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging.resources.merges += "META-INF/LICENSE.txt"
    buildFeatures {
        aidl = true
        compose = true
        buildConfig = true
    }
}

trickuild {
    codename.set("MUR")
    buildNumber {
        enabled.set(true)
        timeZone.set("Asia/Tokyo")
    }
    roulette { enabled.set(false) }
}

dependencies {
    implementation(libs.pyrite)
    implementation(libs.goldy.core)
    implementation(libs.goldy.compose)
    implementation(libs.work)
    implementation(libs.activity)
    implementation(libs.core)
    implementation(libs.lifecycle)
    implementation(libs.compose.ui)
    implementation(libs.foundation)
    implementation(libs.animation)
    implementation(libs.material)
    implementation(libs.icons)
    implementation(libs.nearby)
    implementation(libs.protobuf.lite)
    implementation(libs.coroutines.android)
    implementation(libs.coroutines.play)
    implementation(libs.okhttp)
    testImplementation(libs.okhttp.tls)
    testImplementation(libs.json)
    testImplementation(libs.junit)
    androidTestImplementation(libs.android.junit)
    androidTestImplementation(libs.ui.test)
    debugImplementation(libs.test.manifest)
}
