import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

/**
 * Signing is fully environment driven so that CI (GitHub Actions) can materialise the
 * keystore at build time and delete it right after the build. Local builds stay unsigned
 * unless the same variables are exported.
 *
 *   ANDROID_KEYSTORE_FILE   absolute path to the .jks/.keystore
 *   ANDROID_STORE_PASSWORD
 *   ANDROID_KEY_ALIAS
 *   ANDROID_KEY_PASSWORD
 */
val keystorePath: String? = System.getenv("ANDROID_KEYSTORE_FILE")
val releaseKeystore: java.io.File? = keystorePath
    ?.takeIf { it.isNotBlank() }
    ?.let { file(it) }
val hasReleaseSigning: Boolean = releaseKeystore?.exists() == true

val appVersionName: String =
    (project.findProperty("versionName") as String?)
        ?: System.getenv("VERSION_NAME")
        ?: "1.0.0"

val appVersionCode: Int =
    (project.findProperty("versionCode") as String?)?.toIntOrNull()
        ?: System.getenv("VERSION_CODE")?.toIntOrNull()
        ?: 1

android {
    namespace = "com.emmaneyboy.multdnstt"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.emmaneyboy.multdnstt"
        minSdk = 24
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName

        // Ship only English UI strings; AndroidX/Compose otherwise bundle
        // hundreds of unused translations.
        resourceConfigurations += listOf("en")

        buildConfigField("String", "GO_CORE_VERSION", "\"1.0.0\"")
    }

    // Produce one APK per ABI plus a universal APK that contains every ABI.
    // The gomobile AAR (built in CI) and the staged hev-socks5-tunnel natives
    // must provide the same four ABIs.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
            isUniversalApk = true
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseKeystore
                storePassword = System.getenv("ANDROID_STORE_PASSWORD")
                keyAlias = System.getenv("ANDROID_KEY_ALIAS")
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            // Minify debug builds too so CI artifacts (and sideloaded builds)
            // do not carry every unused Compose icon, translation and class.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = if (hasReleaseSigning) signingConfigs.getByName("release") else null
        }
    }

    dependenciesInfo {
        // Drop the dependency-metadata block from APK/AAB.
        includeInApk = false
        includeInBundle = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/DEPENDENCIES",
                "META-INF/*.kotlin_module",
                "META-INF/*.md",
                "META-INF/*.txt",
                "META-INF/*.version",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/INDEX.LIST",
                "DebugProbesKt.bin",
            )
        }
        jniLibs {
            useLegacyPackaging = false
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // gomobile bind output, produced by the GitHub Actions workflows.
    implementation(files("libs/multdnstt-core.aar"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)

    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.zxing.core)
    // Google code scanner: QR scanning with no CAMERA permission or camera code.
    implementation(libs.gms.code.scanner)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
