// Build logic of the root project, moved from its build script.
import junitbuild.extensions.modularProjects

plugins {
	id("com.diffplug.spotless")
}

// These read the version catalog, which the accessor generation of precompiled scripts lacks.
apply(plugin = "junitbuild.base-conventions")
apply(plugin = "junitbuild.checkstyle-nohttp")
apply(plugin = "junitbuild.jacoco-aggregation-conventions")

dependencies {
	modularProjects.forEach {
		"jacocoAggregation"(it)
	}
}

// The checks of the included build `gradle/plugins` would otherwise never run in CI.
tasks.named("check") {
	dependsOn(gradle.includedBuild("plugins").task(":declarative:integTest"))
}

spotless {
	format("misc") {
		target("*.gradle.kts", "*/*.gradle.kts", "gradle/plugins/**/*.gradle.kts")
		targetExclude("gradle/plugins/**/build/**")
		leadingSpacesToTabs()
		trimTrailingWhitespace()
		endWithNewline()
	}
	yaml {
		target(
			"*.yml", "*.yaml",
			".github/**/*.yml", ".github/**/*.yaml",
			"gradle/**/*.yml", "gradle/**/*.yaml"
		)
	}
}
