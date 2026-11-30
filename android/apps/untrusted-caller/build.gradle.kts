import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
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

android {
    namespace = "com.paos.untrusted.caller"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.paos.untrusted.caller"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("untrustedTest") {
            val ksPath = signingProps.getProperty("paos.untrusted.storeFile")
            if (!ksPath.isNullOrBlank() && file(ksPath).exists()) {
                storeFile = file(ksPath)
                storePassword = signingProps.getProperty("paos.untrusted.storePassword")
                keyAlias = signingProps.getProperty("paos.untrusted.keyAlias")
                keyPassword = signingProps.getProperty("paos.untrusted.keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            val untrustedCfg = signingConfigs.getByName("untrustedTest")
            if (untrustedCfg.storeFile != null) {
                signingConfig = untrustedCfg
            }
        }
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
    implementation(project(":android:transport-binder"))
    implementation(libs.androidx.core.ktx)

    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
}
