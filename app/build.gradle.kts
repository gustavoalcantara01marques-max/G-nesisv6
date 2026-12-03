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
        versionCode = 30
        versionName = "9"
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

    // v8: chave fixa do Gênesis (genesis.jks, neste projeto). Todas as versões saem com a mesma
    // assinatura, então a próxima atualiza por cima da anterior sem apagar modelos e galeria.
    // Não troque nem apague este arquivo: com outra chave o Android recusa a atualização.
    signingConfigs {
        create("genesis") {
            storeFile = file("genesis.jks")
            storePassword = "genesis-app-v8"
            keyAlias = "genesis"
            keyPassword = "genesis-app-v8"
            enableV1Signing = true
            enableV2Signing = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("genesis")
        }
        debug {
            signingConfig = signingConfigs.getByName("genesis")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    // v8.1: a verificação de lint não bloqueia o APK (o build não para por um aviso)
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    // Modelos ficam sem compressao para serem copiados rapido
    androidResources { noCompress += listOf("onnx") }
}

dependencies {
    // v9: ONNX Runtime mais novo (kernels ARM mais rápidos). Para voltar à versão antiga, troque
    // ortVersion em gradle.properties para 1.19.2.
    implementation("com.microsoft.onnxruntime:onnxruntime-android:${project.findProperty("ortVersion") ?: "1.22.0"}")
    implementation("androidx.core:core:1.13.1")
    implementation("com.google.mlkit:translate:17.0.3")
    testImplementation("junit:junit:4.13.2")
}
