pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "beebeeb-drive"
include(":app")

fun folder(property: String): File = rootDir.resolve(providers.gradleProperty(property).get()).canonicalFile

// android-kit reads core's folder from this property, and an included build does not see the gradle.properties of this one.
gradle.startParameter.projectProperties =
    gradle.startParameter.projectProperties + ("beebeeb.core.dir" to folder("beebeeb.core.dir").path)

includeBuild(folder("beebeeb.kit.dir"))
