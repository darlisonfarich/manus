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
try {
    val listener = object : org.gradle.internal.logging.events.OutputEventListener {
        override fun onOutput(event: org.gradle.internal.logging.events.OutputEvent) {
            val m = event.toString()
            if (m.startsWith("e: ") || m.contains("\ne: ")) {
                println("::error::KOTLIN " + m.replace("\n", " | ").take(1000))
            }
        }
    }
    @Suppress("UNCHECKED_CAST")
    val registry = (gradle as org.gradle.internal.service.ServiceRegistry)
    registry.get(org.gradle.internal.logging.LoggingManagerInternal::class.java)
        .addOutputEventListener(listener)
    println("::error::DIAG listener registrado")
} catch (t: Throwable) {
    println("::error::DIAG listener falhou " + t)
}
