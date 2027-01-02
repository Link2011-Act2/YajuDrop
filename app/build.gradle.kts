import groovy.json.JsonOutput
import org.gradle.api.artifacts.component.ModuleComponentIdentifier

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.trickuild)
}

android {
    namespace = "jp.linkserver.yajudrop"
    compileSdk { version = release(37) }

    defaultConfig {
        applicationId = "jp.linkserver.yajudrop"
        minSdk = 29
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0-IntDev"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging.resources.merges += "META-INF/LICENSE.txt"
    buildFeatures {
        aidl = true
        compose = true
        buildConfig = true
    }
}

trickuild {
    codename.set("MUR")
    buildNumber {
        enabled.set(true)
        timeZone.set("Asia/Tokyo")
    }
    roulette { enabled.set(false) }
}

dependencies {
    implementation(libs.pyrite)
    implementation(libs.goldy.core)
    implementation(libs.goldy.compose)
    implementation(libs.work)
    implementation(libs.activity)
    implementation(libs.core)
    implementation(libs.lifecycle)
    implementation(libs.compose.ui)
    implementation(libs.foundation)
    implementation(libs.animation)
    implementation(libs.material)
    implementation(libs.icons)
    implementation(libs.nearby)
    implementation(libs.protobuf.lite)
    implementation(libs.coroutines.android)
    implementation(libs.coroutines.play)
    implementation(libs.okhttp)
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    testImplementation(libs.okhttp.tls)
    testImplementation(libs.json)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    androidTestImplementation(libs.android.junit)
    androidTestImplementation(libs.ui.test)
    androidTestImplementation(libs.espresso)
    debugImplementation(libs.test.manifest)
}

// Use the packaged artifacts for each variant, excluding test tools and dependency constraints.
abstract class GenerateOssLicenses : DefaultTask() {
    @get:Input abstract val coordinates: ListProperty<String>
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val entries = mutableListOf<Map<String, String>>()
        fun add(title: String, url: String, license: String = "Apache-2.0", coordinate: String = "") {
            entries += mapOf("title" to title, "url" to url, "license" to license, "coordinate" to coordinate)
        }
        val github = "https://github.com/"
        val modules = coordinates.get().map { it.substringBeforeLast(':') }.toSet()
        for (coordinate in coordinates.get()) {
            val (group, module) = coordinate.split(':')
            fun library(title: String, url: String, license: String = "Apache-2.0") =
                add(title, url, license, coordinate)

            when {
                group == "com.google.android.gms" -> continue // Proprietary Google Play services.
                group.startsWith("androidx.") -> {
                    val prefix = if (group.startsWith("androidx.compose")) "Compose" else "AndroidX"
                    val base = module.removeSuffix("-android")
                    val name = (if ("$group:$base" in modules) module else base).split('-').joinToString(" ") {
                        when (it) {
                            "sqlite" -> "SQLite"
                            "viewmodel" -> "ViewModel"
                            "ui", "ktx", "jvm" -> it.uppercase()
                            else -> it.replaceFirstChar { c -> c.uppercase() }
                        }
                    }
                    library("$prefix $name", "https://android.googlesource.com/platform/frameworks/support/")
                }
                group == "com.android.tools.build" && module == "apksig" ->
                    library("Android apksig", "https://android.googlesource.com/platform/tools/apksig/")
                group == "com.google.guava" -> library("Guava · $module", github + "google/guava")
                group == "dev.rikka.shizuku" -> library("Shizuku API", github + "RikkaApps/Shizuku-API", "MIT")
                group == "com.squareup.okhttp3" -> library("OkHttp", github + "square/okhttp")
                group == "com.squareup.okio" -> library("Okio", github + "square/okio")
                group == "io.noties.markwon" -> library("Markwon · $module", github + "noties/Markwon")
                group == "org.jetbrains.kotlin" -> library(module, github + "JetBrains/kotlin")
                group == "org.jetbrains.kotlinx" && module.startsWith("kotlinx-coroutines") ->
                    library(module, github + "Kotlin/kotlinx.coroutines")
                group == "org.jetbrains.kotlinx" && module.startsWith("kotlinx-serialization") ->
                    library(module, github + "Kotlin/kotlinx.serialization")
                group == "org.jetbrains" && module == "annotations" ->
                    library("JetBrains Annotations", github + "JetBrains/java-annotations")
                group == "org.jspecify" -> library("JSpecify", github + "jspecify/jspecify")
                group == "com.github.Link2011-Act2.Goldy" -> continue
                group == "com.github.Link2011-Act2" && module == "Pyrite" ->
                    add("Android Back Motion", "https://android.googlesource.com/platform/frameworks/base/")
                group == "com.google.protobuf" && module == "protobuf-javalite" ->
                    library("Protocol Buffers Java Lite", github + "protocolbuffers/protobuf", "BSD-3-Clause")
                group == "com.atlassian.commonmark" ->
                    library(module, github + "commonmark/commonmark-java", "BSD-2-Clause")
                else -> error("Review the OSS license for $coordinate")
            }
        }
        add("LocalSend · Verification icon order", "https://github.com/localsend/localsend/blob/v1.19.1/app/lib/util/fingerprint_alphabet.dart")
        add("Material Icons · Google (subset)", "https://github.com/google/material-design-icons", "CC-BY-4.0")
        add("Material Symbols", "https://github.com/google/material-design-icons")
        val index = outputDir.file("licenses/index.json").get().asFile
        index.parentFile.mkdirs()
        index.writeText(JsonOutput.toJson(entries.sortedBy { it.getValue("title").lowercase() }))
    }
}

androidComponents.onVariants { variant ->
    val artifacts = variant.runtimeConfiguration.incoming.artifacts.resolvedArtifacts
    val task = tasks.register<GenerateOssLicenses>("generate${variant.name.replaceFirstChar { it.uppercase() }}OssLicenses") {
        coordinates.set(artifacts.map { files ->
            files.mapNotNull { file ->
                val id = file.id.componentIdentifier as? ModuleComponentIdentifier ?: return@mapNotNull null
                "${id.group}:${id.module}:${id.version}"
            }.distinct().sorted()
        })
    }
    variant.sources.assets?.addGeneratedSourceDirectory(task, GenerateOssLicenses::outputDir)
}
