import groovy.json.JsonSlurper
import org.gradle.process.ExecSpec
import javax.inject.Inject

// Concord adapter module. Packaged only in -PproxyCore=concord builds
// (see app/build.gradle.kts); in default mihomo builds it is compileOnly
// there, so its Kotlin is type-checked but no Rust is built and no .so
// is packaged.
//
// libconcord.so is built from a pinned Concord checkout, not a git
// submodule: the snapshot push path cannot create gitlinks, and a pinned
// clone in CI makes the core version explicit and reviewable. The
// checkout defaults to <repo>/concord (gitignored); override with
// -PconcordDir=<path> or CONCORD_DIR. Bump CONCORD_COMMIT in
// .github/workflows/build-concord.yaml and here together, after diffing
// concord/schema/api.json against ConcordCore's RPC usage.
plugins {
    kotlin("android")
    id("com.android.library")
    id("kotlinx-serialization")
}

android {
    // Root script derives namespace from the module name, which contains
    // a hyphen here; pin a valid one.
    namespace = "com.github.kr328.clash.core.concord"
    // No layouts/bindings here; dataBinding would generate a
    // DataBinderMapperImpl that app collects at compile time, crashing
    // non-concord builds where this module is compileOnly. Root script
    // also excludes this module; keep both in sync.
    buildFeatures {
        dataBinding {
            isEnabled = false
        }
    }
    defaultConfig {
        // arm64 only for now (the test device); other ABIs get no
        // libconcord.so and the concord build would fail to load there.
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
    // ConcordNative uses @Keep; don't rely on databinding's transitive
    // annotation dependency to resolve it.
    implementation(libs.androidx.core)
}

// --- libconcord.so + JNI glue (modelled on FlClash android/core cargoCore) ---

abstract class CargoConcord : DefaultTask() {
    @get:Inject
    abstract val execOperations: ExecOperations

    @get:Inject
    abstract val fileSystemOperations: FileSystemOperations

    /** Pinned Concord checkout (contains xtask, bins/android). */
    @get:Internal
    abstract val concordDirectory: DirectoryProperty

    /** This module's Rust JNI glue crate. */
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
        val concord = concordDirectory.get().asFile
        require(concord.resolve("xtask").isDirectory) {
            "Concord checkout not found at $concord; clone concord-net/concord " +
                "at the pinned commit there or pass -PconcordDir=<path>"
        }
        val ndk = ndkDirectory.get().asFile
        val bin = ndk.resolve("toolchains/llvm/prebuilt").listFiles()
            ?.firstOrNull { it.isDirectory }?.resolve("bin")
            ?: throw GradleException("The NDK at $ndk has no prebuilt toolchain")
        val host = bin.parentFile
        val api = androidApi.get()
        val triple = "aarch64-linux-android"
        val underscored = triple.replace('-', '_')
        val clang = bin.resolve("aarch64-linux-android$api-clang").path
        val dist = temporaryDir.resolve("dist/arm64-v8a")
        // boring-sys assembles its own Android CMake arguments, which
        // recent CMake rejects at link time; it honours a toolchain file.
        val toolchain = temporaryDir.resolve("arm64-v8a.toolchain.cmake")
        toolchain.writeText(
            """
            set(ANDROID_ABI "arm64-v8a")
            set(ANDROID_PLATFORM "android-$api")
            include("${ndk.resolve("build/cmake/android.toolchain.cmake").path.replace('\\', '/')}")
            """.trimIndent(),
        )
        val ndkEnvironment: ExecSpec.() -> Unit = {
            environment("ANDROID_NDK_HOME", ndk.path)
            environment("ANDROID_NDK_ROOT", ndk.path)
            environment("CC_$underscored", clang)
            environment("CXX_$underscored", "$clang++")
            environment("AR_$underscored", bin.resolve("llvm-ar").path)
            environment("CARGO_TARGET_${underscored.uppercase()}_LINKER", clang)
            environment("CMAKE_TOOLCHAIN_FILE_$underscored", toolchain.path)
            // bindgen runs the host's libclang, which does not know the NDK sysroot.
            environment(
                "BINDGEN_EXTRA_CLANG_ARGS_$underscored",
                "--sysroot=${host.resolve("sysroot").path} --target=aarch64-linux-android$api",
            )
            // The APK ships no libc++_shared.so for boring-sys to load.
            environment("BORING_BSSL_RUST_CPPLIB", "c++_static")
            environment("CONCORD_PRODUCT_NAME", "ClashMetaForAndroid")
            // Concord's tsnet library is Go and its build script refuses
            // any toolchain but the exact version pinned in its go.mod
            // (go1.27.3 at the pinned commit, GOTOOLCHAIN=local). The go
            // on PATH in CI is MetaCubeX's patched 1.26 for the mihomo
            // lib, so CI installs an official 1.27.3 alongside and points
            // CONCORD_GO at it; tsnet reads GO before PATH.
            System.getenv("CONCORD_GO")?.let { environment("GO", it) }
            // Fat LTO + codegen-units=1: cap parallelism unless the
            // caller set it (CI also adds swap; see WORKFLOW-CHANGES.md).
            if (System.getenv("CARGO_BUILD_JOBS") == null) {
                environment("CARGO_BUILD_JOBS", "2")
            }
        }
        // xtask runs on the host; --target host-tuple keeps cargo from
        // building the whole workspace for Android just to run it.
        execOperations.exec {
            ndkEnvironment()
            workingDir(concord)
            commandLine(
                "cargo", "run", "--locked", "--target", "host-tuple", "-p", "xtask", "--",
                "dist", "--target", triple, "--out", dist.path,
            )
        }
        execOperations.exec {
            ndkEnvironment()
            environment("CONCORD_LIB_DIR", dist.path)
            // The .so is read back from <glue>/target below; pin it so an
            // ambient CARGO_TARGET_DIR cannot move the output.
            environment(
                "CARGO_TARGET_DIR",
                glueDirectory.get().asFile.resolve("target").path,
            )
            workingDir(glueDirectory.get().asFile)
            commandLine("cargo", "build", "--release", "--locked", "--target", triple)
        }
        val manifest = JsonSlurper().parse(dist.resolve("dist.json")) as Map<*, *>
        // Fail here, not at runtime, if dist did not publish the core
        // library. The tsnet (Tailscale) library is deliberately NOT
        // packaged: it is a second Go binary (tens of MB), Concord loads
        // it lazily via dlopen only when a Tailscale node is used, and a
        // missing library surfaces as a node error, not a crash
        // (crates/tsnet Library::load). xtask dist still builds it —
        // there is no switch to skip that — so CI still needs the
        // pinned official Go, it just does not ship.
        val published = listOf("core").map { key ->
            val file = (manifest[key] as? Map<*, *>)?.get("file") as? String
                ?: throw GradleException("dist.json has no '$key' library")
            dist.resolve(file)
        }
        val glue = glueDirectory.get().asFile
            .resolve("target/$triple/release/libcore_jni.so")
        val out = outputDirectory.get().asFile
        fileSystemOperations.delete { delete(out) }
        (published + glue).forEach { file ->
            file.copyTo(out.resolve("arm64-v8a/${file.name}"), overwrite = true)
        }
    }
}

val concordDir = providers.gradleProperty("concordDir")
    .orElse(providers.environmentVariable("CONCORD_DIR"))
    .map { File(it) }
    .orElse(rootProject.layout.projectDirectory.dir("concord").asFile)

val proxyCore = providers.gradleProperty("proxyCore").orElse("mihomo").get()

val cargoConcord = tasks.register<CargoConcord>("cargoConcord") {
    // Only the concord build may run this: in mihomo/meow builds the
    // module is compileOnly for type-checking, and there is no Concord
    // checkout to build from.
    onlyIf { proxyCore == "concord" }
    // Concord sources live outside this module's inputs; always rebuild
    // rather than risk shipping a stale .so. Cargo itself is incremental.
    outputs.upToDateWhen { false }
    concordDirectory.set(layout.dir(concordDir))
    glueDirectory.set(layout.projectDirectory.dir("jni"))
    ndkDirectory.set(androidComponents.sdkComponents.ndkDirectory)
    // CMFA minSdk is 21, but FlClash ships Concord at 24 and the core is
    // only verified there; the concord build targets API 24+ devices.
    androidApi.set(24)
    outputDirectory.set(layout.buildDirectory.dir("cargo/jniLibs"))
}

if (proxyCore == "concord") {
    androidComponents {
        onVariants { variant ->
            variant.sources.jniLibs?.addGeneratedSourceDirectory(
                cargoConcord, CargoConcord::outputDirectory
            )
        }
    }
}
