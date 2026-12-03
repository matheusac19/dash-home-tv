import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.dashhome.tv.core.ui"
    compileSdk = libs.versions.compileSdk.get().toInt()
    resourcePrefix = "dash_"

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
    }

    buildTypes {
        create("medicao") { initWith(getByName("release")) }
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
    api(libs.androidx.recyclerview)
    implementation(libs.okhttp) // LogoLoader (o cliente é o do app)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
}
