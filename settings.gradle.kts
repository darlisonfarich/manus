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
include(":core", ":app", ":gadgetlink", ":hiddenapi-stub")



// TEMP diagnostico CI (remover depois)
gradle.buildFinished {
    val f = failure
    if (f != null) {
        var c: Throwable? = f
        var depth = 0
        while (c != null && depth < 8) {
            val msg = (c.message ?: c.toString()).replace("\n", " | ")
            println("::error::BUILDFAIL " + c.javaClass.simpleName + ": " + msg.take(1200))
            c = c.cause
            depth++
        }
    }
}
