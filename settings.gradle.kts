rootProject.name = "ClashMetaForAndroid"

include(":app")
include(":core")
include(":core-concord")
include(":core-meow")
include(":service")
include(":design")
include(":common")
include(":hideapi")

pluginManagement {
    repositories {
        mavenLocal()
        mavenCentral()
        gradlePluginPortal()
    }
}
