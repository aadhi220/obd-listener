plugins {
    id("com.android.library")
}

// The app's screens and features. Each build (an app module) adds its own parts through Extensions.
android {
    namespace = "com.obdl.dash"
    compileSdk = 36
    defaultConfig {
        minSdk = 21          // generic head units often run old Android
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(project(":obd"))
    testImplementation("junit:junit:4.13.2")  // unit tests only
}

// Bundle the layouts designed in the PC dashboard (obddash/layouts) into the library's assets. The path is relative
// to this module, so it also works when another Gradle build includes this repo.
val copyLayouts by tasks.registering(Copy::class) {
    from(file("../../obddash/layouts")) { include("*.json") }
    into(layout.projectDirectory.dir("src/main/assets/layouts"))
}
tasks.named("preBuild") { dependsOn(copyLayouts) }
