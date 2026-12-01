plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.prompt3d.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.prompt3d.app"
        minSdk = 29
        targetSdk = 34
        versionCode = 26
        versionName = "6"
        ndk { abiFilters += listOf("arm64-v8a") }
        externalNativeBuild {
            cmake { cppFlags += listOf("-std=c++17") }
        }
        // Modelos grandes (SF3D, SDXS) sao baixados das Releases deste repositorio
        val repo = System.getenv("GITHUB_REPOSITORY") ?: "usuario/repositorio"
        buildConfigField("String", "RELEASES_URL", "\"https://github.com/$repo/releases/download/\"")
    }

    buildFeatures { buildConfig = true }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Assinado com a chave de debug para poder instalar direto pelo celular
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    // Modelos ficam sem compressao para serem copiados rapido
    androidResources { noCompress += listOf("onnx") }
}

dependencies {
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.19.2")
    implementation("androidx.core:core:1.13.1")
    implementation("com.google.mlkit:translate:17.0.3")
    testImplementation("junit:junit:4.13.2")
}
