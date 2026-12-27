import java.io.File

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

val repository: File = rootDir.parentFile
/** One version for every platform: MARKETING_VERSION in the Mac app's project.yml. scripts/release-android.sh can build another one. */
val marketingVersion: String = System.getenv("INKPAD_VERSION") ?: Regex("MARKETING_VERSION: \"([0-9.]+)\"")
    .find(repository.resolve("project.yml").readText())!!.groupValues[1]

android {
    namespace = "app.inkpad"
    compileSdk {
        version = release(36) { minorApiLevel = 1 }
    }
    ndkVersion = "27.1.12297006"

    defaultConfig {
        applicationId = "app.inkpad.inkpad"
        minSdk = 28
        targetSdk = 36
        versionName = marketingVersion
        // 1.1.10 is 1001010: always rises with the version, as Android requires of an update.
        versionCode = marketingVersion.split(".").map(String::toInt).let { (major, minor, patch) ->
            check(minor < 1000 && patch < 1000) { "Version $marketingVersion: with a part of 1000 or more, updates could not be installed" }
            major * 1_000_000 + minor * 1000 + patch
        }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        externalNativeBuild {
            cmake { arguments += listOf("-DANDROID_STL=c++_static", "-DINKPAD_REPOSITORY=$repository") }
        }
    }

    // The release key, only while scripts/release-android.sh builds. Without it a release build is unsigned; it never falls back to the debug key.
    val keystore: String? = System.getenv("INKPAD_KEYSTORE")
    if (keystore != null) signingConfigs.create("release") {
        storeFile = file(keystore)
        storePassword = System.getenv("INKPAD_KEY_PASSWORD")
        keyAlias = "inkpad"
        keyPassword = storePassword
    }

    buildTypes {
        debug { applicationIdSuffix = ".debug" }
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    testOptions { unitTests.isReturnDefaultValues = true }
}

/** The data files every platform shares: upstream's (from vendor/) and Inkpad's own themes, as assets/upstream/; the licences as assets/legal/. */
abstract class UpstreamDataTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val models: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val themes: ConfigurableFileCollection

    /** upstream's Function List parsers. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val parsers: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val licences: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val output: DirectoryProperty

    @TaskAction
    fun copy() {
        val root = output.get().asFile
        root.deleteRecursively()
        check(models.files.size == 2 && models.files.all(File::isFile)) { "vendor/upstream is missing: run scripts/build-deps-android.sh" }
        models.files.forEach { it.copyTo(root.resolve("upstream/${it.name}")) }
        // Inkpad's own themes come last, as on the Mac.
        themes.files.forEach { it.copyTo(root.resolve("upstream/themes/${it.name}"), overwrite = true) }
        parsers.files.forEach { it.copyTo(root.resolve("upstream/functionList/${it.name}")) }
        licences.files.forEach { it.copyTo(root.resolve("legal/${it.name}")) }
    }
}

/** upstream's function list test files, which the device tests compare the parsers with. */
abstract class FunctionListFixturesTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val fixtures: DirectoryProperty

    @get:OutputDirectory
    abstract val output: DirectoryProperty

    @TaskAction
    fun copy() {
        val root = output.get().asFile
        root.deleteRecursively()
        fixtures.get().asFile.copyRecursively(root.resolve("functionList"))
    }
}

val upstream: File = repository.resolve("vendor/upstream/PowerEditor")
androidComponents {
    onVariants { variant ->
        val task = tasks.register<UpstreamDataTask>("copy${variant.name.replaceFirstChar { it.uppercase() }}UpstreamData") {
            models.from(upstream.resolve("src/langs.model.xml"), upstream.resolve("src/stylers.model.xml"))
            themes.from(fileTree(upstream.resolve("installer/themes")) { include("*.xml") })
            themes.from(fileTree(repository.resolve("Themes")) { include("*.xml") })
            parsers.from(fileTree(upstream.resolve("installer/functionList")) { include("*.xml") })
            licences.from(repository.resolve("NOTICE"), repository.resolve("LICENSE"))
        }
        variant.sources.assets?.addGeneratedSourceDirectory(task, UpstreamDataTask::output)
        variant.androidTest?.sources?.assets?.let { assets ->
            val tests = tasks.register<FunctionListFixturesTask>("copy${variant.name.replaceFirstChar { it.uppercase() }}FunctionListFixtures") {
                fixtures.set(upstream.resolve("Test/FunctionList"))
            }
            assets.addGeneratedSourceDirectory(tests, FunctionListFixturesTask::output)
        }
    }
}

tasks.withType<Test>().configureEach {
    // The unit tests read the real data files.
    systemProperty("inkpad.repository", repository.path)
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
