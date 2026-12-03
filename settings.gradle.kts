pluginManagement {
    repositories {
        google()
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

rootProject.name = "DashHomeTV"

include(":app")
include(":core:player")
include(":core:ui")
include(":core:security")
include(":core:sources")
include(":core:data")
include(":core:engine")
