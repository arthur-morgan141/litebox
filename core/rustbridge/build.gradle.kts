import org.gradle.api.tasks.testing.Test

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

val rustDir = rootProject.file("rust")
val jniLibsDir = layout.projectDirectory.dir("src/main/jniLibs")
val uniffiOutDir = layout.buildDirectory.dir("generated/uniffi/kotlin")

val osName = System.getProperty("os.name").lowercase()
val hostLibName = when {
    osName.contains("win") -> "litebox_core.dll"
    osName.contains("mac") -> "liblitebox_core.dylib"
    else -> "liblitebox_core.so"
}
val hostLib = rustDir.resolve("target/debug/$hostLibName")

val cargoExecutable: String = listOf(
    File(System.getProperty("user.home"), ".cargo/bin/cargo"),
    File("/usr/local/cargo/bin/cargo"),
).firstOrNull { it.exists() }?.absolutePath ?: "cargo"

val ndkHomeFromProps: String? = run {
    val propsFile = rootProject.file("local.properties")
    if (propsFile.exists()) {
        propsFile.readLines()
            .firstOrNull { it.startsWith("ndk.dir=") }
            ?.substringAfter("ndk.dir=")
            ?.trim()
    } else null
}

fun resolveNdkDir(configuredNdkDir: File): File? = listOfNotNull(
    System.getenv("ANDROID_NDK_HOME")?.takeIf { it.isNotBlank() }?.let(::File),
    ndkHomeFromProps?.takeIf { it.isNotBlank() }?.let(::File),
    configuredNdkDir,
).firstOrNull { it.isDirectory }

android {
    namespace = "com.litebox.core.rustbridge"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    defaultConfig {
        minSdk = 32
        consumerProguardFiles("consumer-rules.pro")
    }

    sourceSets["main"].java.srcDir(uniffiOutDir)

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    testOptions {
        unitTests.all {
            val pslAssetFile = rootProject.file("app/src/main/assets/public_suffix_list.dat")
            it.inputs.file(pslAssetFile).withPathSensitivity(PathSensitivity.NONE)
            it.systemProperty("jna.library.path", hostLib.parentFile.absolutePath)
            it.systemProperty("litebox.pslAssetPath", pslAssetFile.absolutePath)
        }
    }
}

val sharedRustInputs: TaskInputs.() -> Unit = {
    dir(rustDir.resolve("litebox-core/src"))
    listOf(
        "Cargo.toml",
        "Cargo.lock",
        "rust-toolchain.toml",
        "litebox-core/Cargo.toml",
        "litebox-core/build.rs",
    ).forEach { file(rustDir.resolve(it)) }
}

val buildRustAndroid by tasks.registering(Exec::class) {
    group = "rust"
    description = "Compile litebox-core to Android .so (16 KB aligned) via cargo-ndk"
    workingDir = rustDir
    inputs.sharedRustInputs()
    inputs.file(rustDir.resolve(".cargo/config.toml"))
    outputs.dir(jniLibsDir)

    val cargoBinDir = File(cargoExecutable).parent
    if (cargoBinDir != null) {
        environment("PATH", "$cargoBinDir${File.pathSeparator}${System.getenv("PATH") ?: ""}")
    }
    if (System.getenv("ANDROID_NDK_HOME").isNullOrBlank()) {
        val fallbackNdk = resolveNdkDir(android.ndkDirectory)?.absolutePath
            ?: ndkHomeFromProps?.takeIf { it.isNotBlank() }
            ?: android.ndkDirectory.absolutePath
        environment("ANDROID_NDK_HOME", fallbackNdk)
    }

    commandLine(
        cargoExecutable, "ndk",
        "-t", "arm64-v8a",
        "-t", "armeabi-v7a",
        "-t", "x86_64",
        "-P", "32",
        "-o", jniLibsDir.asFile.absolutePath,
        "build", "--release", "-p", "litebox-core"
    )
}

val buildRustHostForBindgen by tasks.registering(Exec::class) {
    group = "rust"
    description = "Build unstripped host debug library for UniFFI metadata inspection"
    workingDir = rustDir
    inputs.sharedRustInputs()
    outputs.file(hostLib)

    val cargoBinDir = File(cargoExecutable).parent
    if (cargoBinDir != null) {
        environment("PATH", "$cargoBinDir${File.pathSeparator}${System.getenv("PATH") ?: ""}")
    }

    commandLine(cargoExecutable, "build", "-p", "litebox-core")
}

val generateUniffiBindings by tasks.registering(Exec::class) {
    group = "rust"
    description = "Generate UniFFI Kotlin bindings from unstripped host debug library"
    dependsOn(buildRustHostForBindgen)
    workingDir = rustDir
    inputs.dir(rustDir.resolve("litebox-core/src"))
    inputs.dir(rustDir.resolve("uniffi-bindgen/src"))
    inputs.file(rustDir.resolve("uniffi-bindgen/Cargo.toml"))
    inputs.file(rustDir.resolve("Cargo.lock"))
    inputs.file(hostLib)
    outputs.dir(uniffiOutDir)

    val cargoBinDir = File(cargoExecutable).parent
    if (cargoBinDir != null) {
        environment("PATH", "$cargoBinDir${File.pathSeparator}${System.getenv("PATH") ?: ""}")
    }

    doFirst {
        uniffiOutDir.get().asFile.mkdirs()
    }

    commandLine(
        cargoExecutable, "run", "-p", "uniffi-bindgen", "--",
        "generate",
        "--library", hostLib.absolutePath,
        "--language", "kotlin",
        "--out-dir", uniffiOutDir.get().asFile.absolutePath
    )
}

val verify16KbAlignment by tasks.registering {
    group = "verification"
    description = "Verify all Android liblitebox_core.so LOAD segments have >= 16 KB (0x4000) ELF alignment"
    dependsOn(buildRustAndroid)

    val abis = listOf("arm64-v8a", "armeabi-v7a", "x86_64")
    val soFiles = abis.associateWith { abi -> jniLibsDir.file("$abi/liblitebox_core.so").asFile }
    inputs.files(soFiles.values)

    val configuredNdkDir = android.ndkDirectory
    val resolvedNdkDir = resolveNdkDir(configuredNdkDir)
    val hostTag = when {
        osName.contains("mac") -> "darwin-x86_64"
        osName.contains("win") -> "windows-x86_64"
        else -> "linux-x86_64"
    }
    val readelfExe = if (osName.contains("win")) "llvm-readelf.exe" else "llvm-readelf"

    doLast {
        val ndkDir = resolvedNdkDir
            ?: throw GradleException(
                "Android NDK directory not found (checked ANDROID_NDK_HOME, local.properties ndk.dir, and $configuredNdkDir)",
            )
        val readelf = ndkDir.resolve("toolchains/llvm/prebuilt/$hostTag/bin/$readelfExe")
        if (!readelf.isFile) {
            throw GradleException("llvm-readelf not found at ${readelf.absolutePath}")
        }
        val minAlign = 0x4000L
        soFiles.forEach { (abi, soFile) ->
            if (!soFile.isFile) {
                throw GradleException("Missing native library for $abi: ${soFile.absolutePath}")
            }
            val process = ProcessBuilder(readelf.absolutePath, "-lW", soFile.absolutePath)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val exitCode = process.waitFor()
            if (exitCode != 0) {
                throw GradleException("llvm-readelf exited with $exitCode for $abi/${soFile.name}:\n$output")
            }
            val loadAligns = output.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .mapNotNull { line ->
                    val tokens = line.split(Regex("\\s+"))
                    if (tokens.firstOrNull() == "LOAD") {
                        val alignToken = tokens.last()
                        val parsed = if (alignToken.startsWith("0x", ignoreCase = true)) {
                            alignToken.substring(2).toLongOrNull(16)
                        } else {
                            alignToken.toLongOrNull()
                        } ?: throw GradleException(
                            "Unable to parse LOAD alignment '$alignToken' in $abi/${soFile.name}: $line",
                        )
                        parsed to alignToken
                    } else {
                        null
                    }
                }
                .toList()
            if (loadAligns.isEmpty()) {
                throw GradleException("No LOAD program headers found in $abi/${soFile.name}")
            }
            loadAligns.forEach { (align, rawToken) ->
                if (align < minAlign || align % minAlign != 0L) {
                    throw GradleException(
                        "ELF LOAD segment in $abi/${soFile.name} has alignment $rawToken ($align); expected >= 0x4000 and multiple of 0x4000",
                    )
                }
            }
            logger.lifecycle("Verified 16 KB ELF alignment (${loadAligns.size} LOAD segments) for $abi/${soFile.name}")
        }
    }
}

tasks.named("preBuild") {
    dependsOn(buildRustAndroid, generateUniffiBindings)
}

tasks.withType<Test>().configureEach {
    dependsOn(buildRustHostForBindgen)
}

dependencies {
    implementation(libs.jna.aar) {
        artifact { type = "aar" }
    }
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(libs.jna.jvm) {
        artifact { type = "jar" }
    }
}
