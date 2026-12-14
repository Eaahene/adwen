plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Website that hosts the APK and the model catalog (GitHub Pages).
val siteUrl = (project.findProperty("adwen.siteUrl") as String?) ?: "https://eaahene.github.io/adwen"

android {
    namespace = "app.adwen"
    compileSdk = 36
    ndkVersion = "29.0.13113456"

    defaultConfig {
        applicationId = "app.adwen"
        minSdk = 26
        targetSdk = 35
        versionCode = (project.findProperty("adwen.versionCode") as String?)?.toInt() ?: 1
        versionName = (project.findProperty("adwen.versionName") as String?) ?: "0.1.0"
        buildConfigField("String", "CATALOG_URL", "\"$siteUrl/models.json\"")
        buildConfigField("String", "SITE_URL", "\"$siteUrl\"")

        externalNativeBuild {
            cmake {
                arguments += listOf("-DCMAKE_BUILD_TYPE=Release", "-DANDROID_STL=c++_shared")
            }
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = false
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // Release signing: set ADWEN_KEYSTORE (base64), ADWEN_KEYSTORE_PASSWORD, ADWEN_KEY_ALIAS,
    // ADWEN_KEY_PASSWORD as GitHub secrets. Without them the build uses the
    // checked-in test key, so updates still install over each other.
    signingConfigs {
        create("release") {
            val ks = System.getenv("ADWEN_KEYSTORE_FILE")
            if (ks != null && file(ks).exists()) {
                storeFile = file(ks)
                storePassword = System.getenv("ADWEN_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ADWEN_KEY_ALIAS")
                keyPassword = System.getenv("ADWEN_KEY_PASSWORD")
            } else {
                storeFile = rootProject.file("keystore/test.keystore")
                storePassword = "adwen-test"
                keyAlias = "adwen-test"
                keyPassword = "adwen-test"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            applicationIdSuffix = ".debug"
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
    packaging {
        jniLibs { useLegacyPackaging = true }  // ggml loads its CPU backends from the lib folder
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.06.00")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.1")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")
    implementation("androidx.compose.ui:ui")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // Reading text out of PDF textbooks for the Library (teacher mode)
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
}
