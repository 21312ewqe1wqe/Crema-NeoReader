pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositories { google(); mavenCentral(); maven("https://maven.ghostscript.com") }
}
rootProject.name = "CremaNeoReader"
include(":app")
