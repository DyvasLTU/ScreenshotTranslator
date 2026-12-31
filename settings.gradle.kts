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
        maven {
            url = uri("https://jitpack.io")
            content {
                includeGroup("cz.adaptech.tesseract4android")
                includeGroup("com.github.adaptech-cz.Tesseract4Android")
                includeGroup("com.github.adaptech-cz")
            }
        }
    }
}

rootProject.name = "ScreenshotTranslator"
include(":app")
