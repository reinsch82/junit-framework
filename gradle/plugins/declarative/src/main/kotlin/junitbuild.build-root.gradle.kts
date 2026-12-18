// Build logic of the root project, moved from its build script.
import junitbuild.extensions.modularProjects
import junitbuild.xdl.applyBaseConventions
import junitbuild.xdl.applyCheckstyleNohttp
import junitbuild.xdl.applyJacocoAggregationConventions

plugins {
	id("com.diffplug.spotless")
}

applyBaseConventions()
applyCheckstyleNohttp()
applyJacocoAggregationConventions()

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
