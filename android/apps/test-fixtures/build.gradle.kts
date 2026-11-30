import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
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
    namespace = "com.paos.test.fixtures"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.paos.test.fixtures"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "PAOS_CERT_SHA256", "\"$pinnedCertSha256\"")
    }

    signingConfigs {
        // Intentionally signed with the FIRST-PARTY key so we can test:
        // 1. Same-signed non-Gateway caller cannot bypass NotesAgentService
        // 2. Duplicate appId from same-signed app cannot hijack Notes routing/permissions
        // 3. Real Binder slow-response timeout + idempotent retry
        // 4. Real Binder malformed/wrong-ID/oversized response rejection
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
    }

    buildFeatures {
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
    implementation(libs.androidx.core.ktx)

    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.kotlinx.coroutines.test)
}
