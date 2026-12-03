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

rootProject.name = "HamburgerTerminal"
include(":app")
include(":core:res")
include(":core:common")
include(":core:prefs")
include(":core:root")
include(":core:termux")
include(":core:terminal")
include(":core:fs")
include(":designsystem")
