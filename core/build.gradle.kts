import android.databinding.tool.ext.capitalizeUS
import com.github.kr328.golang.GolangBuildTask
import com.github.kr328.golang.GolangPlugin

plugins {
    kotlin("android")
    id("com.android.library")
    id("kotlinx-serialization")
    id("golang-android")
}

val golangSource = file("src/main/golang/native")

// Concord builds ship no mihomo Go kernel: skip the golang source sets
// (no externalGolangBuild tasks, no libclash.so) and the CMake bridge
// (no libbridge.so) entirely. The Bridge/MihomoCore Kotlin stays compiled
// but is never touched — Clash.core is swapped in attachBaseContext and
// nothing else references Bridge (MainActivity's version string goes
// through ProxyCore.coreVersion). Default mihomo builds are unchanged.
val proxyCore = providers.gradleProperty("proxyCore").orElse("mihomo").get()
val buildMihomoNative = proxyCore == "mihomo"

if (buildMihomoNative) golang {
    sourceSets {
        create("alpha") {
            tags.set(listOf("foss","with_gvisor","cmfa"))
            srcDir.set(file("src/foss/golang"))
        }
        create("meta") {
            tags.set(listOf("foss","with_gvisor","cmfa"))
            srcDir.set(file("src/foss/golang"))
        }
        all {
            fileName.set("libclash.so")
            packageName.set("cfa/native")
        }
    }
}

android {
    if (!buildMihomoNative) {
        // Belt and braces: even if a stale libclash/libbridge is lying in
        // a jniLibs dir, keep it out of the concord APK.
        packaging {
            jniLibs {
                excludes += setOf("**/libclash.so", "**/libbridge.so")
            }
        }
    }
    productFlavors {
        all {
            externalNativeBuild {
                cmake {
                    arguments("-DGO_SOURCE:STRING=${golangSource}")
                    arguments("-DGO_OUTPUT:STRING=${GolangPlugin.outputDirOf(project, null, null)}")
                    arguments("-DFLAVOR_NAME:STRING=$name")
                }
            }
        }
    }

    if (buildMihomoNative) {
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
            }
        }
    }
}

dependencies {
    implementation(project(":common"))

    implementation(libs.androidx.core)
    implementation(libs.kotlin.coroutine)
    implementation(libs.kotlin.serialization.json)
}

afterEvaluate {
    tasks.withType(GolangBuildTask::class.java).forEach {
        it.inputs.dir(golangSource)
        // The plugin stays applied (its Kotlin DSL accessor is used
        // above); with no source sets it should create no build tasks,
        // but disable any it does create in concord builds.
        if (!buildMihomoNative) it.enabled = false
    }
}

// Honour -PABI_FILTERS (see root build.gradle.kts) so single-ABI
// mihomo builds don't wire golang/CMake tasks for unselected ABIs.
val selectedAbis = (findProperty("ABI_FILTERS") as String?)
    ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
    ?.takeIf { it.isNotEmpty() }
val abis = listOf("arm64-v8a" to "Arm64V8a", "armeabi-v7a" to "ArmeabiV7a", "x86" to "X86", "x86_64" to "X8664")
    .filter { selectedAbis == null || it.first in selectedAbis }

if (buildMihomoNative) androidComponents.onVariants { variant ->
    val cmakeName = if (variant.buildType == "debug") "Debug" else "RelWithDebInfo"

    abis.forEach { (abi, goAbi) ->
        tasks.configureEach {
            if (name.startsWith("buildCMake$cmakeName[$abi]")) {
                dependsOn("externalGolangBuild${variant.name.capitalizeUS()}$goAbi")
                println("Set up dependency: $name -> externalGolangBuild${variant.name.capitalizeUS()}$goAbi")
            }
        }
    }
}