// Maven Central の CDN が不安定な環境向けに、Google の公式ミラーを先に参照する（中身は Maven Central と同じ）。
val centralMirror = "https://maven-central.storage-download.googleapis.com/maven2"

pluginManagement {
    repositories {
        maven("https://maven-central.storage-download.googleapis.com/maven2")
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        maven(centralMirror)
        mavenCentral()
    }
}
rootProject.name = "zero-tap-signin-stub"
