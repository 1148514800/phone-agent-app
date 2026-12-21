import java.util.Properties

plugins {
    alias(libs.plugins.ksp)
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

fun loadPaosSigningProps(): Properties {
    val props = Properties()
    val envPath = System.getenv("PAOS_SIGNING_PROPS")
    val envRoot = System.getenv("PAOS_ENV_ROOT")
    val pointerFile = rootProject.file(".paos-env-root")
    val defaultFile = rootProject.file(".dev-env/keystores/signing.properties")
    val candidate = when {
        !envPath.isNullOrBlank() -> file(envPath)
        pointerFile.exists() -> file("${pointerFile.readText().trim()}/keystores/signing.properties")
        !envRoot.isNullOrBlank() -> file("$envRoot/keystores/signing.properties")
        else -> defaultFile
    }
    if (candidate.exists()) {
        candidate.inputStream().use { props.load(it) }
    }
    return props
}

val signingProps = loadPaosSigningProps()

android {
    namespace = "com.paos.gallery"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.paos.gallery"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "0.2.0"
        val pin = signingProps.getProperty("paos.certSha256", "")
        buildConfigField("String", "PAOS_CERT_SHA256", "\"$pin\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    signingConfigs {
        create("paosDev") {
            val ksPath = signingProps.getProperty("paos.storeFile")
            if (!ksPath.isNullOrBlank() && file(ksPath).exists()) {
                storeFile = file(ksPath)
                storePassword = signingProps.getProperty("paos.storePassword")
                keyAlias = signingProps.getProperty("paos.keyAlias")
                keyPassword = signingProps.getProperty("paos.keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            val devConfig = signingConfigs.getByName("paosDev")
            if (devConfig.storeFile != null) {
                signingConfig = devConfig
            }
        }
        release {
            isMinifyEnabled = false
            val devConfig = signingConfigs.getByName("paosDev")
            if (devConfig.storeFile != null) {
                signingConfig = devConfig
            }
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation(project(":android:agent-sdk"))
    implementation(project(":android:app-locale"))
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.onnxruntime.android)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    testImplementation(libs.junit4)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.onnxruntime.jvm)

    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.kotlinx.coroutines.test)
}
