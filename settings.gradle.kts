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
            if (m.contains(".kt") && m.contains("e: ") && !m.contains("::error")) {
                println("::error::KOTLIN " + m.replace("\n", " | ").take(1000))
            }
        }
    }
    val services = gradle.javaClass.getMethod("getServices").invoke(gradle)
    val lmClass = Class.forName("org.gradle.internal.logging.LoggingManagerInternal")
    val lm = services.javaClass.getMethod("get", Class::class.java).invoke(services, lmClass)
    lmClass.getMethod("addOutputEventListener", org.gradle.internal.logging.events.OutputEventListener::class.java)
        .invoke(lm, listener)
    println("::error::DIAG listener registrado")
} catch (t: Throwable) {
    println("::error::DIAG listener falhou " + t + " cause=" + t.cause)
}
