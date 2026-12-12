plugins {
    id("com.android.application")
    id("com.google.devtools.ksp")
    id("dagger.hilt.android.plugin")
    id("kotlinx-serialization")
    id("org.jetbrains.kotlin.plugin.compose")
    id("androidx.room")
}

// Version lives here so the APK Workshop workflow can read it.
android {
    defaultConfig {
        versionCode = 10
        versionName = "1.0.9"
    }
}

// The rest of the Ame build configuration (Groovy DSL).
apply(from = "ame.gradle")
