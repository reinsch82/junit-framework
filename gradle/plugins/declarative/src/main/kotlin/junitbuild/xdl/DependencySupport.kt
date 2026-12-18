package junitbuild.xdl

import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.artifacts.ExternalModuleDependency
import org.gradle.api.artifacts.MinimalExternalModuleDependency
import org.gradle.api.artifacts.ModuleDependency
import org.gradle.api.artifacts.VersionCatalog
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.artifacts.dsl.DependencyCollector
import org.gradle.api.provider.Provider
import org.gradle.kotlin.dsl.exclude
import org.gradle.kotlin.dsl.the

// Turns the `Dependency` values of the schema into Gradle dependencies.

internal val Project.libs: VersionCatalog
	get() = the<VersionCatalogsExtension>().named("libs")

// Adds the dependencies once the configuration exists: a block's reaction may create it after the
// root's reaction ran. The project fails if no plugin creates it.
internal fun Project.addDependencies(configuration: String, notations: Provider<List<Dependency>>) {
	val list = notations.orNull?.takeIf { it.isNotEmpty() } ?: return
	configurations.named { it == configuration }.configureEach {
		list.forEach { addDependency(configuration, it) }
	}
	afterEvaluate {
		if (configurations.findByName(configuration) == null) {
			throw GradleException(
				"Project '$path' declares dependencies in '$configuration', but no plugin of the project " +
					"creates that configuration. Is a block such as `testFixtures {}` missing?"
			)
		}
	}
}

internal fun Project.addDependency(configuration: String, notation: Dependency) {
	when (notation) {
		is Dependency.StringValue -> dependencies.add(configuration, notation.value)
		is ProjectDependency -> dependencies.add(configuration, projectDependency(notation))
		is LibraryDependency -> {
			val library = library(notation.library().get())
			if (notation.platform().get()) {
				dependencies.addProvider(configuration, dependencies.platform(library))
			} else {
				dependencies.addProvider<MinimalExternalModuleDependency, ExternalModuleDependency>(configuration, library) {
					configure(notation)
				}
			}
		}
		is BundleDependency -> dependencies.add(configuration, bundle(notation.bundle().get()))
	}
}

internal fun DependencyCollector.add(project: Project, notation: Dependency) {
	when (notation) {
		is Dependency.StringValue -> add(notation.value)
		is ProjectDependency -> add(project.projectDependency(notation) as org.gradle.api.artifacts.Dependency)
		is LibraryDependency -> {
			val library = project.library(notation.library().get())
			if (notation.platform().get()) {
				add(project.dependencies.platform(library))
			} else {
				add(library) { configure(notation) }
			}
		}
		is BundleDependency -> bundle(project.bundle(notation.bundle().get()))
	}
}

internal fun Project.addConstraints(configuration: String, constraints: Provider<List<Constraint>>) {
	constraints.orNull?.forEach { constraint ->
		dependencies.constraints.add(configuration, constraint.module().get()) {
			version {
				require(constraint.require().get())
			}
			constraint.because().orNull?.let { because(it) }
		}
	}
}

private fun Project.projectDependency(notation: ProjectDependency): Any {
	val dependency = dependencies.project(mapOf("path" to notation.project().get())) as ModuleDependency
	notation.feature().orNull?.let { feature ->
		dependency.capabilities { requireFeature(feature) }
	}
	notation.because().orNull?.let { dependency.because(it) }
	return when {
		notation.testFixtures().get() -> dependencies.testFixtures(dependency)
		notation.platform().get() -> dependencies.platform(dependency)
		else -> dependency
	}
}

private fun ExternalModuleDependency.configure(notation: LibraryDependency) {
	notation.excludeGroup().orNull?.let { exclude(group = it) }
	notation.because().orNull?.let { because(it) }
}

private fun Project.library(alias: String) =
	libs.findLibrary(alias)
		.orElseThrow { IllegalArgumentException("No library '$alias' in the version catalog 'libs'") }

private fun Project.bundle(alias: String) =
	libs.findBundle(alias)
		.orElseThrow { IllegalArgumentException("No bundle '$alias' in the version catalog 'libs'") }
