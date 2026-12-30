pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "phone-agent-app"

include(":android:protocol-core")
include(":android:memory-core")
include(":android:agent-core")
include(":android:model-openai-compatible")
include(":android:transport-binder")
include(":android:agent-sdk")
include(":android:app-locale")
include(":android:phone-gateway")
include(":android:phone-agent")
include(":android:apps:notes")
include(":android:apps:todo")
include(":android:apps:calendar")
include(":android:apps:camera")
include(":android:apps:gallery")
include(":android:apps:expense")
include(":android:apps:alarm")
include(":android:apps:untrusted-caller")
include(":android:apps:test-fixtures")
include(":network-core")
include(":transport-https")
include(":desktop-gateway")
include(":desktop-cli")
