import org.gradle.process.ExecSpec
import javax.inject.Inject

// meow-rs adapter module. Packaged only in -PproxyCore=meow builds
// (see app/build.gradle.kts); in other builds it is compileOnly there,
// so its Kotlin is type-checked but no Rust is built and no .so ships.
//
// The Rust crate in jni/ is the meow-android FFI glue copied in-tree
// (engine + tun2socks + protect/owner + LAN mixed listener), with
// meow-* crates pinned by rev to the user's fork
// aab11bcc2233/meow-rs f758ced (fake-ip-filter-mode: rule). Bump every
// meow-* rev in jni/Cargo.toml together, and jni/Cargo.lock with it.
plugins {
    kotlin("android")
    id("com.android.library")
    id("kotlinx-serialization")
}

android {
    namespace = "com.github.kr328.clash.core.meow"
    // No layouts/bindings here; dataBinding would generate a
    // DataBinderMapperImpl that app collects at compile time, crashing
    // non-meow builds where this module is compileOnly. Root script
    // also excludes this module; keep both in sync.
    buildFeatures {
        dataBinding {
            isEnabled = false
        }
    }
    defaultConfig {
        ndk {
            abiFilters.clear()
            abiFilters += listOf("arm64-v8a")
        }
    }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":common"))
    implementation(libs.kotlin.coroutine)
    implementation(libs.kotlin.serialization.json)
    implementation(libs.androidx.core)
}

// --- libmeow_android_ffi.so (modelled on core-concord's cargoConcord) ---

abstract class CargoMeow : DefaultTask() {
    @get:Inject
    abstract val execOperations: ExecOperations

    @get:Inject
    abstract val fileSystemOperations: FileSystemOperations

    @get:Internal
    abstract val glueDirectory: DirectoryProperty

    @get:Internal
    abstract val ndkDirectory: DirectoryProperty

    @get:Input
    abstract val androidApi: Property<Int>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun build() {
        val ndk = ndkDirectory.get().asFile
        val bin = ndk.resolve("toolchains/llvm/prebuilt").listFiles()
            ?.firstOrNull { it.isDirectory }?.resolve("bin")
            ?: throw GradleException("The NDK at $ndk has no prebuilt toolchain")
        val host = bin.parentFile
        val api = androidApi.get()
        val triple = "aarch64-linux-android"
        val underscored = triple.replace('-', '_')
        val clang = bin.resolve("aarch64-linux-android$api-clang").path
        // boring-sys assembles its own Android CMake arguments; it
        // honours a toolchain file (same wrapper as core-concord and
        // meow-android's cargo exec).
        val toolchain = temporaryDir.resolve("arm64-v8a.toolchain.cmake")
        toolchain.writeText(
            """
            set(ANDROID_ABI "arm64-v8a")
            set(ANDROID_PLATFORM "android-$api")
            include("${ndk.resolve("build/cmake/android.toolchain.cmake").path.replace('\\', '/')}")
            """.trimIndent(),
        )
        val glue = glueDirectory.get().asFile
        execOperations.exec {
            environment("ANDROID_NDK_HOME", ndk.path)
            environment("ANDROID_NDK_ROOT", ndk.path)
            environment("CC_$underscored", clang)
            environment("CXX_$underscored", "$clang++")
            environment("AR_$underscored", bin.resolve("llvm-ar").path)
            environment("CARGO_TARGET_${underscored.uppercase()}_LINKER", clang)
            environment("CMAKE_TOOLCHAIN_FILE_$underscored", toolchain.path)
            environment(
                "BINDGEN_EXTRA_CLANG_ARGS_$underscored",
                "--sysroot=${host.resolve("sysroot").path} --target=aarch64-linux-android$api",
            )
            // The APK ships no libc++_shared.so for boring-sys to load.
            environment("BORING_BSSL_RUST_CPPLIB", "c++_static")
            // 16 KB page alignment (meow-android passes the same flag
            // through rust-android-gradle).
            environment(
                "CARGO_TARGET_${underscored.uppercase()}_RUSTFLAGS",
                "-C link-arg=-Wl,-z,max-page-size=16384",
            )
            environment("CARGO_TARGET_DIR", glue.resolve("target").path)
            if (System.getenv("CARGO_BUILD_JOBS") == null) {
                environment("CARGO_BUILD_JOBS", "2")
            }
            workingDir(glue)
            commandLine("cargo", "build", "--release", "--locked", "--target", triple)
        }
        val lib = glue.resolve("target/$triple/release/libmeow_android_ffi.so")
        require(lib.isFile) { "cargo did not produce $lib" }
        val out = outputDirectory.get().asFile
        fileSystemOperations.delete { delete(out) }
        lib.copyTo(out.resolve("arm64-v8a/${lib.name}"), overwrite = true)
    }
}

val proxyCore = providers.gradleProperty("proxyCore").orElse("mihomo").get()

val cargoMeow = tasks.register<CargoMeow>("cargoMeow") {
    // Only the meow build may run this: in mihomo/concord builds the
    // module is compileOnly for type-checking, no Rust is built.
    onlyIf { proxyCore == "meow" }
    outputs.upToDateWhen { false }
    glueDirectory.set(layout.projectDirectory.dir("jni"))
    ndkDirectory.set(androidComponents.sdkComponents.ndkDirectory)
    // Same floor as the Concord build; user device is far above it.
    androidApi.set(24)
    outputDirectory.set(layout.buildDirectory.dir("cargo/jniLibs"))
}

if (proxyCore == "meow") {
    androidComponents {
        onVariants { variant ->
            variant.sources.jniLibs?.addGeneratedSourceDirectory(
                cargoMeow, CargoMeow::outputDirectory
            )
        }
    }
}
