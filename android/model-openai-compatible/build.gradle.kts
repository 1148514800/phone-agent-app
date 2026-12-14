plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    api(project(":android:agent-core"))
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)

    testImplementation(libs.junit4)
    testImplementation(libs.kotlinx.coroutines.test)
}

// Opt-in local CPU measurements, deliberately separate from correctness tests and live LLMs.
tasks.register<JavaExec>("benchmarkAgentHotPaths") {
    group = "verification"
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.paos.model.openai.AgentHotPathsBenchmark")
    maxHeapSize = "512m"
}
