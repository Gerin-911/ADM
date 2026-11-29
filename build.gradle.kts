// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.hilt) apply false
}

tasks.register("checkArchitecture") {
    group = "verification"
    description = "Enforces architecture boundary guardrails across modules."

    val dependencyPairs = mutableListOf<Pair<String, String>>()
    subprojects {
        val projName = this.path
        configurations.all {
            dependencies.withType<ProjectDependency>().all {
                val depPath = this.path
                dependencyPairs.add(projName to depPath)
            }
        }
    }

    doLast {
        val violations = mutableListOf<String>()

        for ((projName, depPath) in dependencyPairs) {
            // a) feature:X has project(":feature:Y") (X != Y)
            if (projName.startsWith(":feature:") && depPath.startsWith(":feature:") && projName != depPath) {
                violations.add("Violation (a): Feature module $projName has forbidden dependency on feature module $depPath")
            }

            // b) core:crypto has any project(...) dependency
            if (projName == ":core:crypto" && projName != depPath) {
                violations.add("Violation (b): Core module :core:crypto has forbidden project dependency on $depPath")
            }

            // c) core:* module has dependency on :feature:* or :app
            if (projName.startsWith(":core:") && (depPath.startsWith(":feature:") || depPath == ":app")) {
                violations.add("Violation (c): Core module $projName has forbidden dependency on $depPath")
            }

            // d) module other than :app has dependency on :app
            if (projName != ":app" && depPath == ":app") {
                violations.add("Violation (d): Module $projName has forbidden dependency on :app")
            }
        }

        if (violations.isNotEmpty()) {
            throw GradleException("Architecture Check Failed:\n" + violations.distinct().joinToString("\n"))
        } else {
            println("Architecture check passed: All dependency rules satisfied.")
        }
    }
}

tasks.register("check") {
    group = "verification"
    dependsOn("checkArchitecture")
}
