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
        // P4：Termux terminal-emulator / terminal-view 的 AAR 只在 JitPack 上有
        // （坐标 com.termux.termux-app:terminal-{emulator,view}:0.118.0）。
        // 用 content 过滤，避免 Gradle 把其他依赖也拿去 JitPack 上试一遍、拖慢同步。
        maven("https://jitpack.io") {
            content {
                includeGroup("com.termux.termux-app")
            }
        }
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
