import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

fun loadPaosSigningProps(): Properties {
    val props = Properties()
    val envPath = System.getenv("PAOS_SIGNING_PROPS")
    val defaultFile = rootProject.file(".dev-env/keystores/signing.properties")
    val pointerFile = rootProject.file(".paos-env-root")
    val candidate = when {
        !envPath.isNullOrBlank() -> file(envPath)
        pointerFile.exists() -> file("${pointerFile.readText().trim()}/keystores/signing.properties")
        else -> defaultFile
    }
    if (candidate.exists()) {
        candidate.inputStream().use { props.load(it) }
    }
    return props
}

val signingProps = loadPaosSigningProps()
val pinnedCertSha256 = signingProps.getProperty("paos.certSha256", "")

android {
    namespace = "com.paos.phoneagent"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.paos.phoneagent"
        minSdk = 26
        targetSdk = 35
        versionCode = 39
        versionName = "0.8.5"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "PAOS_CERT_SHA256", "\"$pinnedCertSha256\"")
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

    sourceSets {
        getByName("main").java.srcDir(rootProject.file("android/apps/expense/src/contract/kotlin"))
        getByName("test").java.srcDir("src/sharedTest/kotlin")
        getByName("androidTest").java.srcDir("src/sharedTest/kotlin")
        getByName("androidTest").assets.srcDir(rootProject.file("tests/conformance"))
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
    implementation(project(":android:phone-gateway"))
    implementation(project(":android:agent-core"))
    implementation(project(":android:memory-core"))
    implementation(project(":android:model-openai-compatible"))
    implementation(project(":android:app-locale"))

    implementation(libs.androidx.core.ktx)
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

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.androidx.work.runtime.ktx)
    // Phase 3.7 On-device LLM inference backend (Google LiteRT-LM 0.8.0; models imported by user, never bundled in APK)
    implementation(libs.google.litertlm.android)

    testImplementation(libs.junit4)
    testImplementation(libs.kotlinx.coroutines.test)

    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.androidx.room.testing)
    androidTestImplementation(libs.androidx.work.testing)
}
