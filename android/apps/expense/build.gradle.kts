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
    namespace = "com.paos.expense"
    compileSdk = 35

    sourceSets.getByName("main").java.srcDir("src/contract/kotlin")
    defaultConfig {
        buildConfigField("boolean", "ENTRY_PILOT", "false")
        applicationId = "com.paos.expense"
        minSdk = 26
        targetSdk = 35
        versionCode = 7
        versionName = "0.1.6"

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
            if (providers.gradleProperty("paosExpensePilot").orNull == "true")
                buildConfigField("boolean", "ENTRY_PILOT", "true")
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

    testImplementation(libs.junit4)
    testImplementation(libs.kotlinx.coroutines.test)

    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.androidx.room.testing)
}
