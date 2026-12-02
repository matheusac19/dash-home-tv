import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

// Stream do spike da Fase 0. Sobrescreva em local.properties (não versionado):
//   spike.streamUrl=https://...
// ou em tempo de execução: adb shell am start ... --es stream_url "<url>"
val localProps = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}
val spikeStreamUrl: String = localProps.getProperty("spike.streamUrl")
    ?: "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8" // stream público de teste (Big Buck Bunny, HLS)

android {
    namespace = "com.dashhome.tv"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "com.dashhome.tv"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = 1
        versionName = "0.0.1"

        buildConfigField("String", "SPIKE_STREAM_URL", "\"${spikeStreamUrl.replace("\"", "\\\"")}\"")
        buildConfigField("boolean", "MEMORY_PROBE", "false")
    }

    buildTypes {
        debug {
            buildConfigField("boolean", "MEMORY_PROBE", "true")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        // Igual ao release (R8, não depurável), assinado com a chave de debug e com a sonda de
        // memória ligada. É a build usada para medir: debug não representa o consumo real.
        create("medicao") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
            buildConfigField("boolean", "MEMORY_PROBE", "true")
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
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.leanback)
}
