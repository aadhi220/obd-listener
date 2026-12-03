plugins {
    id("com.android.library")
}

// Talking to the adapter and the car: transports (BLE, Wi-Fi), the ELM327 layer, PID decoding and channels.
// No screens and no libraries.
android {
    namespace = "com.obdl.obd"
    compileSdk = 36
    defaultConfig {
        minSdk = 21
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
