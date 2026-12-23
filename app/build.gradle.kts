import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption

plugins {
    kotlin("android")
    kotlin("kapt")
    id("com.android.application")
}

// Kernel selection: -PproxyCore=concord packages the Concord adapter
// (core-concord + libconcord.so); default mihomo keeps the original Go
// core. A Gradle property instead of a second flavor dimension: the root
// script already gives every module alpha/meta flavors, and another
// dimension would multiply every module's variants (incl. the golang
// plugin's per-flavor source sets) for a build-time-only choice.
val proxyCore = providers.gradleProperty("proxyCore").orElse("mihomo").get()
require(proxyCore in listOf("mihomo", "concord", "meow")) { "proxyCore must be mihomo, concord or meow" }

android {
    defaultConfig {
        buildConfigField("String", "PROXY_CORE", "\"$proxyCore\"")
    }
    if (proxyCore != "mihomo") {
        // Belt and braces: even if geo files from an earlier mihomo
        // build are lying in src/main/assets, keep them out of the
        // concord APK (downloadGeoFiles below also skips them).
        packaging {
            resources {
                excludes += setOf(
                    "geoip.metadb", "geosite.dat", "ASN.mmdb", "BundleMRS.7z"
                )
            }
        }
    }
}

dependencies {
    compileOnly(project(":hideapi"))

    // compileOnly in mihomo builds so the adapter's Kotlin is still
    // type-checked by default CI, without packaging it or its .so files.
    if (proxyCore == "concord") {
        implementation(project(":core-concord"))
    } else {
        compileOnly(project(":core-concord"))
    }
    if (proxyCore == "meow") {
        implementation(project(":core-meow"))
    } else {
        compileOnly(project(":core-meow"))
    }

    implementation(project(":core"))
    implementation(project(":service"))
    implementation(project(":design"))
    implementation(project(":common"))

    implementation(libs.kotlin.coroutine)
    implementation(libs.androidx.core)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.fragment)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.coordinator)
    implementation(libs.androidx.recyclerview)
    implementation(libs.google.material)
    implementation(libs.quickie.bundled)
    implementation(libs.androidx.activity.ktx)
    // VPN auto-recovery periodic check (VpnRecovery). Plain
    // work-runtime: the -ktx artifact is empty since 2.9.0.
    implementation(libs.androidx.work)
}

tasks.getByName("clean", type = Delete::class) {
    delete(file("release"))
}

val geoFilesDownloadDir = "src/main/assets"

task("downloadGeoFiles") {

    val geoFilesUrls = mapOf(
        "https://github.com/MetaCubeX/meta-rules-dat/releases/download/latest/geoip.metadb" to "geoip.metadb",
        "https://github.com/MetaCubeX/meta-rules-dat/releases/download/latest/geosite.dat" to "geosite.dat",
        // "https://github.com/MetaCubeX/meta-rules-dat/releases/download/latest/country.mmdb" to "country.mmdb",
        "https://github.com/MetaCubeX/meta-rules-dat/releases/download/latest/GeoLite2-ASN.mmdb" to "ASN.mmdb",
        "https://github.com/MetaCubeX/meta-rules-dat/releases/download/latest/BundleMRS.7z" to "BundleMRS.7z",
    ).filterValues {
        // Concord builds bundle no geo data at all: the kernel loads
        // geo files on demand only when a rule actually needs one
        // (GEOIP/GEOSITE/IP-ASN, geosite: references), and then
        // downloads the missing file itself from geox-url and
        // recompiles. Rule-set-only profiles never touch them, and
        // BundleMRS.7z is never read. ~31.7MB raw saved.
        // meow builds are geo-less too (rule-set profile; adapter
        // seeds Country.mmdb from a legacy file when present).
        proxyCore == "mihomo"
    }

    doLast {
        geoFilesUrls.forEach { (downloadUrl, outputFileName) ->
            val url = URL(downloadUrl)
            val outputPath = file("$geoFilesDownloadDir/$outputFileName")
            outputPath.parentFile.mkdirs()
            url.openStream().use { input ->
                Files.copy(input, outputPath.toPath(), StandardCopyOption.REPLACE_EXISTING)
                println("$outputFileName downloaded to $outputPath")
            }
        }
    }
}

afterEvaluate {
    val downloadGeoFilesTask = tasks["downloadGeoFiles"]

    tasks.forEach {
        if (it.name.startsWith("assemble")) {
            it.dependsOn(downloadGeoFilesTask)
        }
    }
}

tasks.getByName("clean", type = Delete::class) {
    delete(file(geoFilesDownloadDir))
}