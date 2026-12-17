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
rootProject.name = "Mika"
include(":core", ":app", ":gadgetlink")

// TEMP diagnostico CI: expoe causa da falha como anotacao (remover depois)
gradle.buildFinished {
    failure?.let { f ->
        var c: Throwable? = f
        while (c != null) {
            println("::error::BUILDFAIL " + c.javaClass.simpleName + ": " + (c.message ?: "").replace("\n", " | ").take(900))
            c = c.cause
        }
    }
}
