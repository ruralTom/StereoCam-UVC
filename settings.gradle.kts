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
        maven { url = uri("https://jcenter.bintray.com/") } // Replacement for jcenter()
        maven { url = uri("https://jitpack.io") }
        maven { url = uri("https://raw.githubusercontent.com/saki4510t/libcommon/master/repository/") }
        maven { url = uri("https://raw.githubusercontent.com/saki4510t/UVCCamera/master/repository/") }
    }
}

rootProject.name = "MeuApp3D"
include(":app")
