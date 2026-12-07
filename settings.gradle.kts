pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()

	}
}
plugins {
	id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    @Suppress("UnstableApiUsage")
	repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
	@Suppress("UnstableApiUsage")
	repositories {
		google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}

rootProject.name = "SMS-Matrix"
include(":app")
 