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
gradle.allprojects {
    tasks.withType(Test).configureEach {
        testLogging { events("failed") }
        afterSuite { desc, result ->
            if (desc.parent == null && result.failedTestCount > 0) {
                println("::error::TESTFAIL suite failed=" + result.failedTestCount)
            }
        }
        onOutput { desc, event ->
            val m = event.message ?: ""
            if (m.contains("FAILED") || m.contains("AssertionError") || m.contains("expected")) {
                println("::error::TESTOUT " + desc + " " + m.replace("\n", " | ").take(900))
            }
        }
    }
}
