// Test-only stand-in for the Claude app UI, used by the emulator tests in CI. Never published.
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.fakeclaude"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.anthropic.claude"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "test"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
