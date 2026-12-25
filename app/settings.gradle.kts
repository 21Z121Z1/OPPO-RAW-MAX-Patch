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
        // ITGSA SharedView Kit official Nexus over HTTPS (443), releases only, restricted to gsai.sdk
        maven {
            url = uri("https://nexus.itgsa.com/repository/sharedViewKit/")
            mavenContent { releasesOnly() }
            content {
                includeGroup("gsai.sdk")
            }
        }
    }
}
rootProject.name = "ImagingCapability"
include(":app")
