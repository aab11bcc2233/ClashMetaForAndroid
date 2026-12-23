@file:Suppress("UNUSED_VARIABLE")

import com.android.build.gradle.AppExtension
import com.android.build.gradle.BaseExtension
import java.net.URL
import java.util.*

buildscript {
    repositories {
        mavenCentral()
        google()
        maven("https://raw.githubusercontent.com/MetaCubeX/maven-backup/main/releases")
    }
    dependencies {
        classpath(libs.build.android)
        classpath(libs.build.kotlin.common)
        classpath(libs.build.kotlin.serialization)
        classpath(libs.build.ksp)
        classpath(libs.build.golang)
    }
}

subprojects {
    repositories {
        mavenCentral()
        google()
        maven("https://raw.githubusercontent.com/MetaCubeX/maven-backup/main/releases")
    }

    val isApp = name == "app"

    // -PABI_FILTERS=arm64-v8a restricts native builds and APK splits to
    // the listed ABIs (comma-separated). Default: all four. Previously
    // the property was passed by CI but read nowhere, so every build
    // packaged splits for all ABIs regardless.
    val allAbis = listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
    val selectedAbis = (findProperty("ABI_FILTERS") as String?)
        ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
        ?.takeIf { it.isNotEmpty() } ?: allAbis
    require(selectedAbis.all { it in allAbis }) {
        "ABI_FILTERS must be a comma-separated subset of $allAbis, got $selectedAbis"
    }

    apply(plugin = if (isApp) "com.android.application" else "com.android.library")

    fun queryConfigProperty(key: String): Any? {
        val localProperties = Properties()
        val localPropertiesFile = rootProject.file("local.properties")
        if (localPropertiesFile.exists()) {
            localProperties.load(localPropertiesFile.inputStream())
        } else {
            return null
        }
        return localProperties.getProperty(key)
    }

    extensions.configure<BaseExtension> {
        buildFeatures.buildConfig = true
        defaultConfig {
            if (isApp) {
                val customApplicationId = queryConfigProperty("custom.application.id") as? String?
                applicationId = customApplicationId.takeIf { it?.isNotBlank() == true } ?: "com.github.metacubex.clash"
            }

            project.name.let { name ->
                // Module names may contain hyphens (core-concord), which
                // are not valid in a namespace; map them to dots.
                namespace = if (name == "app") "com.github.kr328.clash"
                else "com.github.kr328.clash.${name.replace('-', '.')}"
            }

            minSdk = 21
            targetSdk = 35

            versionName = "2.11.38"
            versionCode = 211038

            resValue("string", "release_name", "v$versionName")
            resValue("integer", "release_code", "$versionCode")

            ndk {
                abiFilters += selectedAbis
            }

            externalNativeBuild {
                cmake {
                    abiFilters(*selectedAbis.toTypedArray())
                }
            }

            if (!isApp) {
                consumerProguardFiles("consumer-rules.pro")
            } else {
                setProperty("archivesBaseName", "cmfa-$versionName")
            }
        }

        ndkVersion = "29.0.14206865"

        compileSdkVersion(defaultConfig.targetSdk!!)

        if (isApp) {
            packagingOptions {
                resources {
                    excludes.add("DebugProbesKt.bin")
                }
            }
        }

        productFlavors {
            flavorDimensions("feature")

            val removeSuffix = (queryConfigProperty("remove.suffix") as? String)?.toBoolean() == true

            create("alpha") {
                isDefault = true
                dimension = flavorDimensionList[0]
                if (!removeSuffix) {
                    versionNameSuffix = ".Alpha"
                }


                buildConfigField("boolean", "PREMIUM", "Boolean.parseBoolean(\"false\")")

                resValue("string", "launch_name", "@string/launch_name_alpha")
                resValue("string", "application_name", "@string/application_name_alpha")

                if (isApp && !removeSuffix) {
                    applicationIdSuffix = ".alpha"
                }
            }

            create("meta") {

                dimension = flavorDimensionList[0]
                if (!removeSuffix) {
                    versionNameSuffix = ".Meta"
                }

                buildConfigField("boolean", "PREMIUM", "Boolean.parseBoolean(\"false\")")

                resValue("string", "launch_name", "@string/launch_name_meta")
                resValue("string", "application_name", "@string/application_name_meta")

                if (isApp && !removeSuffix) {
                    applicationIdSuffix = ".meta"
                }
            }
        }

        sourceSets {
            getByName("meta") {
                java.srcDirs("src/foss/java")
            }
            getByName("alpha") {
                java.srcDirs("src/foss/java")
            }
        }

        signingConfigs {
            // Fixed in-repo debug keystore: CI builds without
            // signing.properties (clean public workflow) fall back to
            // the debug config for release; without a fixed keystore
            // AGP generates a fresh debug key per runner, so each APK
            // has a different signature and cannot overlay-install.
            // This keystore is public by design (self-use verification
            // only, never for distribution). Private builds that
            // provide signing.properties + release.keystore are
            // unaffected: release still prefers the "release" config.
            // Stored base64-encoded (keystore/debug.keystore.b64) and
            // decoded here at configuration time.
            val debugKeystore = rootProject.file("keystore/debug.keystore")
            if (!debugKeystore.exists()) {
                val encoded = rootProject.file("keystore/debug.keystore.b64")
                if (encoded.exists()) {
                    debugKeystore.parentFile.mkdirs()
                    debugKeystore.writeBytes(
                        Base64.getMimeDecoder().decode(encoded.readText())
                    )
                }
            }
            getByName("debug") {
                storeFile = debugKeystore
                storeType = "PKCS12"
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }

            val keystore = rootProject.file("signing.properties")
            if (keystore.exists()) {
                create("release") {
                    val prop = Properties().apply {
                        keystore.inputStream().use(this::load)
                    }

                    storeFile = rootProject.file("release.keystore")
                    storePassword = prop.getProperty("keystore.password")!!
                    keyAlias = prop.getProperty("key.alias")!!
                    keyPassword = prop.getProperty("key.password")!!
                }
            }
        }

        buildTypes {
            named("release") {
                isMinifyEnabled = isApp
                isShrinkResources = isApp
                signingConfig = signingConfigs.findByName("release") ?: signingConfigs["debug"]
                proguardFiles(
                    getDefaultProguardFile("proguard-android-optimize.txt"),
                    "proguard-rules.pro"
                )
            }
            named("debug") {
                versionNameSuffix = ".debug"
            }
        }

        buildFeatures.apply {
            dataBinding {
                // core-concord/core-meow have no layouts and are
                // compileOnly in non-matching proxyCore builds; with
                // dataBinding on, app's DataBinderMapperImpl collects
                // their generated mapper at compile time and crashes
                // at startup (NoClassDefFoundError) when the module is
                // not packaged.
                isEnabled = name !in listOf("hideapi", "core-concord", "core-meow")
            }
        }

        if (isApp) {
            this as AppExtension

            splits {
                abi {
                    // Single-ABI builds produce one plain APK instead of
                    // a split + universal pair with identical contents.
                    isEnable = selectedAbis.size > 1
                    isUniversalApk = selectedAbis.size > 1
                    reset()
                    include(*selectedAbis.toTypedArray())
                }
            }
        }

        compileOptions {
            sourceCompatibility = JavaVersion.VERSION_21
            targetCompatibility = JavaVersion.VERSION_21
        }
    }
}

task("clean", type = Delete::class) {
    delete(rootProject.buildDir)
}

tasks.wrapper {
    distributionType = Wrapper.DistributionType.ALL

    doLast {
        val sha256 = URL("$distributionUrl.sha256").openStream()
            .use { it.reader().readText().trim() }

        file("gradle/wrapper/gradle-wrapper.properties")
            .appendText("distributionSha256Sum=$sha256")
    }
}