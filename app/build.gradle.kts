plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.claudevoice.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.claudevoice.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Native speaker-verification libraries: phones are arm; CI's emulator is x86_64.
        // Override with -Pabis=arm64-v8a,armeabi-v7a to keep the APK small.
        val abis = (project.findProperty("abis") as String?) ?: "arm64-v8a,armeabi-v7a,x86_64"
        ndk { abiFilters += abis.split(",").map { it.trim() } }
    }

    androidResources {
        // Models are memory-mapped from assets: keep them uncompressed.
        noCompress += "onnx"
    }

    // Fixed debug key so new APKs install over old ones without uninstalling.
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // sherpa-onnx (Apache-2.0), downloaded by scripts/fetch-models.sh
    implementation(files("libs/sherpa-onnx.aar"))
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("junit:junit:4.13.2")
}
