import java.util.Properties

plugins {
    id("com.android.application")
}

// Release signing: android/signing.properties (gitignored) points at a keystore kept outside the repo.
// Without it, release builds fall back to the debug key so anyone can still build the app.
val signingProps = rootProject.file("signing.properties").takeIf { it.exists() }?.let { f ->
    Properties().apply { f.inputStream().use { load(it) } }
}

android {
    namespace = "com.obdl.dash.app"   // the code keeps package com.obdl.dash; namespaces must differ from :dash
    compileSdk = 36
    defaultConfig {
        applicationId = "com.obdl.dash"
        minSdk = 21          // generic head units often run old Android
        targetSdk = 36
        versionCode = 11
        versionName = "0.6.2"
    }
    signingConfigs {
        if (signingProps != null) create("release") {
            storeFile = file(signingProps.getProperty("storeFile"))
            storePassword = signingProps.getProperty("storePassword")
            keyAlias = signingProps.getProperty("keyAlias")
            keyPassword = signingProps.getProperty("keyPassword")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName(if (signingProps != null) "release" else "debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":dash"))
    testImplementation("junit:junit:4.13.2")  // unit tests only; the app itself has no libraries
}
