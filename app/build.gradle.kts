import java.util.zip.GZIPOutputStream
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.file.RelativePath

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.aboutlibraries.android)
}

android {
    namespace = "net.d7z.net.oss.uvc"
    compileSdk {
        version = release(36)
    }

    defaultConfig {
        applicationId = "net.d7z.net.oss.uvc"
        minSdk = 23
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"

        externalNativeBuild {
            cmake {
                // 关键：libusb 需要特定的 C 标志
                cppFlags.add("-std=c++11")
                arguments.add("-DANDROID_STL=c++_shared")
                // 这里的 abiFilters 决定了生成的 .so 支持哪些手机
            }
        }
    }

    signingConfigs {
        val keystoreFilePath = System.getenv("KEYSTORE_FILE")
        if (keystoreFilePath != null && file(keystoreFilePath).exists()) {
            create("release") {
                storeFile = file(keystoreFilePath)
                storePassword = System.getenv("KEY_STORE_PASSWORD")
                keyAlias = System.getenv("ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            val releaseConfig = signingConfigs.findByName("release")
            if (releaseConfig != null) {
                signingConfig = releaseConfig
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
            isUniversalApk = true
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"

        }
    }
    buildFeatures {
        compose = true
    }

    sourceSets.getByName("main").res.directories.apply {
        clear()
        add("src/main/res")
        add(layout.buildDirectory.dir("generated/res/bundledLicenses").get().asFile.path)
    }
    sourceSets.getByName("debug").jniLibs.directories.apply {
        clear()
        add(layout.buildDirectory.dir("generated/jniLibs/debug").get().asFile.path)
    }
}

aboutLibraries {
    collect {
        configPath = file("../aboutlibraries")
        fetchRemoteLicense = false
        fetchRemoteFunding = false
    }
}

val bundledLicenseSources = mapOf(
    "project_license.gz" to rootProject.layout.projectDirectory.file("LICENSE"),
    "libusb_notice.gz" to layout.projectDirectory.file("src/main/cpp/libusb/COPYING"),
    "libuvc_license.gz" to layout.projectDirectory.file("src/main/cpp/libuvc/LICENSE.txt")
)

val generateBundledLicenseResources by tasks.registering {
    val outputDir = layout.buildDirectory.dir("generated/res/bundledLicenses/raw")

    inputs.files(bundledLicenseSources.values)
    outputs.dir(outputDir)

    doLast {
        val rawDir = outputDir.get().asFile
        if (!rawDir.exists()) {
            rawDir.mkdirs()
        }

        bundledLicenseSources.forEach { (outputName, sourceFile) ->
            val source = sourceFile.asFile
            val target = rawDir.resolve(outputName)
            source.inputStream().buffered().use { input ->
                target.outputStream().buffered().use { fileOutput ->
                    GZIPOutputStream(fileOutput).use { gzipOutput ->
                        input.copyTo(gzipOutput)
                    }
                }
            }
        }
    }
}

val syncDebugNativeLibraries by tasks.registering {
    val cxxDebugDir = layout.buildDirectory.dir("intermediates/cxx/Debug")
    val outputDir = layout.buildDirectory.dir("generated/jniLibs/debug")

    dependsOn("externalNativeBuildDebug")
    inputs.dir(cxxDebugDir)
    outputs.dir(outputDir)

    doLast {
        val sourceRoot = cxxDebugDir.get().asFile
        val targetRoot = outputDir.get().asFile
        if (!sourceRoot.exists()) {
            throw GradleException("Missing CMake debug output: $sourceRoot")
        }
        delete(targetRoot)
        copy {
            from(sourceRoot)
            include("**/obj/*/*.so")
            includeEmptyDirs = false
            duplicatesStrategy = DuplicatesStrategy.EXCLUDE
            eachFile {
                val objIndex = relativePath.segments.indexOf("obj")
                if (objIndex >= 0 && objIndex + 2 < relativePath.segments.size) {
                    relativePath = RelativePath(true, relativePath.segments[objIndex + 1], relativePath.segments.last())
                }
            }
            into(targetRoot)
        }
    }
}

tasks.named("preBuild").configure {
    dependsOn(generateBundledLicenseResources)
}

tasks.matching {
    it.name == "mergeDebugJniLibFolders" ||
        it.name == "mergeDebugNativeLibs" ||
        it.name == "stripDebugDebugSymbols"
}.configureEach {
    dependsOn(syncDebugNativeLibraries)
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.runtime)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.aboutlibraries.compose.m3)
    implementation(libs.material)
    implementation(libs.nanohttpd)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
