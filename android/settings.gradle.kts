pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "ObdDash"
include(":obd")   // adapters, ELM327, PID decoding
include(":dash")  // the app's screens and features, shared by every build
include(":app")   // the GitHub build: com.obdl.dash with its own updater
