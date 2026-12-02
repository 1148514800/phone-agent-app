plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

kotlin {
    jvmToolchain(17)
}

application {
    mainClass.set("com.paos.desktop.cli.MainKt")
}

dependencies {
    implementation(project(":android:protocol-core"))
    implementation(project(":android:agent-core"))
    implementation(project(":network-core"))
    implementation(project(":transport-https"))
    implementation(project(":desktop-gateway"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit4)
    testImplementation(libs.kotlinx.coroutines.test)
}
