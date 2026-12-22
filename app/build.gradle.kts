import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

/**
 * Version aus dem letzten Git-Tag vX.Y.Z, wie MinVer in Monitor-Maintainer:
 * genau auf dem Tag "0.1.0", danach "0.1.1-alpha.N". Product CI setzt -PappVersion=X.Y.Z.
 */
val appVersion: String = providers.gradleProperty("appVersion").orNull ?: run {
    val describe = runCatching {
        providers.exec {
            commandLine("git", "describe", "--tags", "--long", "--match", "v[0-9]*.[0-9]*.[0-9]*")
            isIgnoreExitValue = true
        }.standardOutput.asText.get().trim()
    }.getOrDefault("")
    val match = Regex("""^v(\d+)\.(\d+)\.(\d+)-(\d+)-g[0-9a-f]+$""").find(describe)
    if (match == null) {
        "0.0.1-alpha.0"
    } else {
        val (major, minor, patch, commits) = match.destructured
        if (commits == "0") "$major.$minor.$patch" else "$major.$minor.${patch.toInt() + 1}-alpha.$commits"
    }
}
/** Letzte Ziffer: 0 = Vorabversion, 1 = fertig. So lässt sich 0.1.1 über 0.1.1-alpha.N installieren. */
val appVersionCode: Int = appVersion.substringBefore('-').split('.').map { it.toInt() }
    .let { (major, minor, patch) -> (major * 1_000_000 + minor * 1_000 + patch) * 10 + if ('-' in appVersion) 0 else 1 }

val keystorePath: String? = System.getenv("KEYSTORE_PATH")

android {
    namespace = "io.github.happyviet2003.betterairplay"
    compileSdk = 35
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "io.github.happyviet2003.betterairplay"
        minSdk = 25 // Fire OS 6
        targetSdk = 34
        versionCode = appVersionCode
        versionName = appVersion
        ndk {
            // Fire TV: armeabi-v7a und arm64-v8a. x86_64 nur für den Emulator auf Intel und in der CI.
            abiFilters += setOf("armeabi-v7a", "arm64-v8a", "x86_64")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        if (keystorePath != null) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }

    packaging {
        resources.excludes += setOf("META-INF/versions/9/OSGI-INF/**", "META-INF/NOTICE.md", "META-INF/LICENSE.md")
    }

    lint {
        abortOnError = true
        disable += setOf("OldTargetApi", "GradleDependency", "AndroidGradlePluginVersion", "NewerVersionAvailable")
    }
}

kotlin {
    compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
}

dependencies {
    implementation(project(":core"))
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
}
