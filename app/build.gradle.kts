import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.dashhome.tv"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "com.dashhome.tv"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = 2
        versionName = "0.1.0"

        buildConfigField("boolean", "DIAGNOSTICS", "false")
    }

    buildTypes {
        debug {
            buildConfigField("boolean", "DIAGNOSTICS", "true")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        // Igual ao release (R8, não depurável), assinado com a chave de debug e com os
        // diagnósticos ligados (painel de memória, crash na tela, stream via intent).
        // É a build usada para medir: debug não representa o consumo real.
        create("medicao") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
            buildConfigField("boolean", "DIAGNOSTICS", "true")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    lint {
        // O CI lê o XML e publica os problemas como anotações (ci/lint_annotations.py).
        xmlReport = true
        htmlReport = true
        checkDependencies = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    implementation(project(":core:player"))
    implementation(project(":core:ui"))
    implementation(project(":core:security"))
    implementation(project(":core:data"))
    implementation(project(":core:engine"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.leanback)
}
