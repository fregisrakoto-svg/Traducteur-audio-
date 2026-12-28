plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.exemple.traducteur"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.exemple.traducteur"
        minSdk = 29          // AudioPlaybackCapture exige Android 10 minimum
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { resources.excludes += "META-INF/*" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.alphacephei:vosk-android:0.3.47")   // reconnaissance vocale hors ligne
    implementation("com.google.mlkit:translate:17.0.3")     // traduction hors ligne
}
