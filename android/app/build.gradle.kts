import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.net.URI
import java.security.MessageDigest
import java.util.Properties
import javax.inject.Inject

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// ---------------------------------------------------------------------------------------------
// Shared with desktop Handy: the engine version comes from src-tauri/Cargo.lock and the models
// from the desktop catalog, so the two apps can't drift apart. Downloads happen at BUILD time
// only, are checked against those files' SHA-256, and are cached in android/.cache.
// ---------------------------------------------------------------------------------------------

val repoRoot: File = rootProject.projectDir.parentFile
val cacheDir: File = rootProject.file(".cache")

val enginePin: Pair<String, String> = run {
    val lock = repoRoot.resolve("src-tauri/Cargo.lock").readText()
    val entry = Regex("""name = "transcribe-cpp-sys"\s+version = "([^"]+)"\s+source = "[^"]+"\s+checksum = "([0-9a-f]+)"""")
        .find(lock) ?: error("transcribe-cpp-sys not found in src-tauri/Cargo.lock")
    entry.groupValues[1] to entry.groupValues[2]
}
val engineVersion = enginePin.first
val engineDir: File = cacheDir.resolve("engine/transcribe-cpp-sys-$engineVersion")

/** Khronos headers the engine needs to run on the phone's GPU: name, release and SHA-256 of its archive. */
val gpuHeaders = listOf(
    Triple("Vulkan-Headers", "vulkan-sdk-1.4.370.0", "e5c30210ffe513138552c12f5e3cc98224c9982df6ed93a4b7c76e7a8524ac1e"),
    Triple("SPIRV-Headers", "vulkan-sdk-1.4.370.0", "81774784df75dbb93a5eb0561e66e90f656bf412f5ddd232cce7360e13fe0263"),
)

/** Models offered in the app, with the quantization that suits a phone. */
val phoneModels = linkedMapOf(
    "whisper-tiny" to "Q8_0",
    "whisper-base" to "Q8_0",
    "whisper-small" to "Q8_0",
    "parakeet-tdt-0.6b-v3" to "Q4_K_M",
    "parakeet-ultra" to "Q4_K_M",
    "parakeet-unified-en-0.6b" to "Q4_K_M",
    "whisper-large-v3-turbo" to "Q4_K_M",
    "canary-180m-flash" to "Q8_0",
    "SenseVoiceSmall" to "Q8_0",
    "cohere-transcribe-2.0-nano" to "Q4_K_M",
    "moonshine-base" to "Q8_0",
)

/** Helpers that are always in the APK: speech detection and spoken-language detection. */
val helperModels = linkedMapOf("silero-vad-v6.2" to "F32", "lang-id-voxlingua107-ecapa" to "Q8_0")

val bundledModels: List<String> = providers.gradleProperty("handy.bundledModels").get()
    .split(",").map(String::trim).filter(String::isNotEmpty)

@Suppress("UNCHECKED_CAST")
val catalog: Map<String, Map<String, Any?>> = run {
    val root = JsonSlurper().parse(repoRoot.resolve("src-tauri/src/catalog/catalog.json")) as Map<String, Any?>
    (root["models"] as List<Map<String, Any?>>).associateBy { it["id"] as String }
}

@Suppress("UNCHECKED_CAST")
fun modelEntry(id: String, quant: String): Map<String, Any?> {
    val model = catalog[id] ?: error("Model $id is not in the desktop catalog")
    val file = (model["files"] as Map<String, Map<String, Any?>>)[quant] ?: error("$id has no $quant file")
    return linkedMapOf(
        "id" to id,
        "name" to model["name"],
        "description" to model["description"],
        "license" to model["license"],
        "languages" to model["languages"],
        "translate" to (model["capabilities"] as Map<String, Any?>)["translate"],
        "quant" to quant,
        "filename" to file["filename"],
        "size" to file["size"],
        "sha256" to file["sha256"],
        "url" to "https://huggingface.co/${model["repository"]}/resolve/${model["revision"]}/${file["filename"]}",
        "bundled" to (id in bundledModels || id in helperModels),
    )
}

abstract class FetchFile : DefaultTask() {
    @get:Input abstract val url: Property<String>
    @get:Input abstract val sha256: Property<String>
    @get:OutputFile abstract val target: RegularFileProperty

    @TaskAction
    fun fetch() {
        val file = target.get().asFile
        if (file.exists() && digest(file) == sha256.get()) return
        file.parentFile.mkdirs()
        val part = File(file.path + ".part")
        logger.lifecycle("Downloading ${url.get()}")
        val connection = URI(url.get()).toURL().openConnection()
        connection.setRequestProperty("User-Agent", "gradle")
        connection.getInputStream().use { input -> part.outputStream().use { input.copyTo(it) } }
        val actual = digest(part)
        if (actual != sha256.get()) {
            part.delete()
            throw GradleException("Checksum mismatch for ${url.get()}: expected ${sha256.get()}, got $actual")
        }
        part.renameTo(file)
    }

    private fun digest(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                md.update(buffer, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}

/** Gradle's own tar reader rejects cargo's archives, so this uses the system's (Linux, macOS, Windows 10+). */
abstract class UnpackArchive @Inject constructor(
    private val fs: FileSystemOperations,
    private val exec: ExecOperations,
) : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val archive: RegularFileProperty
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun unpack() {
        fs.delete { delete(outputDir) }
        val dir = outputDir.get().asFile.apply { mkdirs() }
        exec.exec { commandLine("tar", "-xzf", archive.get().asFile.path, "-C", dir.path, "--strip-components=1") }
    }
}

abstract class PrepareAssets @Inject constructor(private val fs: FileSystemOperations) : DefaultTask() {
    @get:Input abstract val catalogJson: Property<String>
    @get:InputFiles @get:PathSensitive(PathSensitivity.NAME_ONLY) abstract val models: ConfigurableFileCollection
    @get:InputFiles @get:PathSensitive(PathSensitivity.NAME_ONLY) abstract val sounds: ConfigurableFileCollection
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun prepare() {
        fs.sync {
            into(outputDir)
            into("models") { from(models) }
            into("sounds") { from(sounds) }
        }
        outputDir.get().file("models.json").asFile.writeText(catalogJson.get())
    }
}

val fetchEngine = tasks.register<FetchFile>("fetchEngine") {
    url = "https://static.crates.io/crates/transcribe-cpp-sys/transcribe-cpp-sys-$engineVersion.crate"
    sha256 = enginePin.second
    target = cacheDir.resolve("engine/transcribe-cpp-sys-$engineVersion.crate")
}

val unpackEngine = tasks.register<UnpackArchive>("unpackEngine") {
    archive = fetchEngine.flatMap { it.target }
    outputDir = engineDir
}

val unpackGpuHeaders = gpuHeaders.map { (name, release, hash) ->
    val fetch = tasks.register<FetchFile>("fetch$name") {
        url = "https://github.com/KhronosGroup/$name/archive/refs/tags/$release.tar.gz"
        sha256 = hash
        target = cacheDir.resolve("gpu/$name-$release.tar.gz")
    }
    tasks.register<UnpackArchive>("unpack$name") {
        archive = fetch.flatMap { it.target }
        outputDir = cacheDir.resolve("gpu/$name")
    }
}

val packedModels = helperModels.map { modelEntry(it.key, it.value) } +
    bundledModels.map { id -> modelEntry(id, phoneModels[id] ?: error("$id is not in phoneModels")) }

val fetchModels = packedModels.map { entry ->
    tasks.register<FetchFile>("fetchModel_${(entry["id"] as String).replace(Regex("[^A-Za-z0-9]"), "_")}") {
        url = entry["url"] as String
        sha256 = entry["sha256"] as String
        target = cacheDir.resolve("models/${entry["filename"]}")
    }
}

val prepareAssets = tasks.register<PrepareAssets>("prepareHandyAssets") {
    catalogJson = JsonOutput.toJson(
        mapOf(
            "engine" to engineVersion,
            "default" to bundledModels.firstOrNull(),
            "models" to phoneModels.map { modelEntry(it.key, it.value) },
            "helpers" to helperModels.map { modelEntry(it.key, it.value) },
        ),
    )
    models.from(fetchModels.map { task -> task.flatMap { it.target } })
    sounds.from(listOf("marimba_start", "marimba_stop", "pop_start", "pop_stop").map { repoRoot.resolve("src-tauri/resources/$it.wav") })
}

// Release signing is read from keystore.properties, which is never committed. Without it the
// release build is signed with the debug key so it can still be installed for testing.
val keystore = Properties().apply {
    rootProject.file("keystore.properties").takeIf(File::exists)?.inputStream()?.use(::load)
}

android {
    namespace = "app.handy"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "app.handy.android"
        minSdk = 36
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "ENGINE_VERSION", "\"$engineVersion\"")
        externalNativeBuild {
            cmake {
                arguments += listOf("-DENGINE_DIR=$engineDir", "-DGPU_HEADERS=${cacheDir.resolve("gpu")}", "-DANDROID_STL=c++_shared", "-DCMAKE_BUILD_TYPE=Release")
            }
        }
    }

    signingConfigs {
        if (keystore.containsKey("storeFile")) {
            create("release") {
                storeFile = rootProject.file(keystore.getProperty("storeFile"))
                storePassword = keystore.getProperty("storePassword")
                keyAlias = keystore.getProperty("keyAlias")
                keyPassword = keystore.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            // x86_64 is only there for the emulator.
            ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            ndk { abiFilters += "arm64-v8a" }
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    externalNativeBuild {
        cmake { path = file("src/main/cpp/CMakeLists.txt") }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    androidResources {
        noCompress += "gguf"
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        // ggml picks the CPU library that fits the phone by scanning a real directory.
        jniLibs.useLegacyPackaging = true
        // ggml compiles its fastest matrix code out of the builds for newer ARM chips (i8mm, SVE)
        // and would pick exactly those there. Without them it picks the one for ARMv8.2.
        if (!project.hasProperty("handy.allVariants")) jniLibs.excludes += listOf("8.6_1", "9.0_1", "9.2_1", "9.2_2").map { "**/libggml-cpu-android_armv$it.so" }
    }
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(prepareAssets) { it.outputDir }
    }
}

tasks.configureEach {
    if (name.startsWith("configureCMake") || name.startsWith("generateJsonModel")) dependsOn(unpackEngine, unpackGpuHeaders)
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    implementation(libs.compose.ui)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
}
