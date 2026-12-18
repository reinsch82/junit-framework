package junitbuild.xdl

import JavaLibraryExtension
import aQute.bnd.gradle.BundleTaskExtension
import aQute.bnd.gradle.Resolve
import junitbuild.metadata.buildMetadata
import org.gradle.api.Project
import org.gradle.api.tasks.WriteProperties
import org.gradle.api.tasks.bundling.Jar
import org.gradle.kotlin.dsl.create
import org.gradle.kotlin.dsl.property
import org.gradle.kotlin.dsl.register
import org.gradle.kotlin.dsl.the
import org.gradle.kotlin.dsl.withType
import java.util.concurrent.Callable

// The OSGi metadata of a published library, and the task `verifyOSGi`, which checks it.

/**
 * Adds OSGi metadata to the published jar of a library: the general bnd instructions of the
 * build, plus those of the project's `osgi {}` block. [publishedJar] names the jar task.
 */
internal fun Project.configureOsgi(data: Osgi, publishedJar: String) {
	val projectDescription = objects.property<String>().convention(provider { project.description })
	val buildMetadata = project.buildMetadata

	// The `jar` and `shadowJar` tasks get the bnd extension, which adds OSGi metadata to the jar.
	tasks.withType<Jar>().named {
		it == "jar" || it == "shadowJar"
	}.configureEach {
		extensions.create<BundleTaskExtension>(BundleTaskExtension.NAME, this).apply {
			properties.set(projectDescription.map {
				mapOf("project.description" to it)
			})
			// These are bnd instructions necessary for generating OSGi metadata.
			// We've generalized these so that they are widely applicable limiting
			// module configurations to special cases.
			setBnd(buildMetadata.map {
				"""
					# Set the Bundle-SymbolicName to the archiveBaseName.
					# We don't use the archiveClassifier which Bnd will use
					# in the default Bundle-SymbolicName value.
					Bundle-SymbolicName: ${'$'}{task.archiveBaseName}

					# Set the Bundle-Name from the project description
					Bundle-Name: ${'$'}{project.description}

					# This tells bnd not to complain if a module doesn't actually import
					# the kotlin and apiguardian packages, but enough modules do to make it a default.
					-fixupmessages.kotlin.import: "Unused Import-Package instructions: \\[kotlin.*\\]";is:=ignore
					-fixupmessages.apiguardian.import: "Unused Import-Package instructions: \\[org.apiguardian.*\\]";is:=ignore
					-fixupmessages.warningsAsErrors: ".*";restrict:=warning;is:=error

					# Don't scan for Class.forName package imports.
					# See https://bnd.bndtools.org/instructions/noclassforname.html
					-noclassforname: true

					# Don't add all the extra headers bnd normally adds.
					# See https://bnd.bndtools.org/instructions/noextraheaders.html
					-noextraheaders: true

					# Don't add the Private-Package header.
					# See https://bnd.bndtools.org/instructions/removeheaders.html
					-removeheaders: Private-Package

					# Instruct the APIGuardianAnnotations how to operate.
					# See https://bnd.bndtools.org/instructions/export_apiguardian.html
					-export-apiguardian: *;version=${'$'}{versionmask;===;${'$'}{version_cleanup;${'$'}{task.archiveVersion}}}

					# Avoid including java packages in Import-Package header to maximize compatibility with older OSGi runtimes.
					# See https://bnd.bndtools.org/instructions/noimportjava.html
					# Issue: https://github.com/junit-team/junit-framework/issues/4733
					-noimportjava: true

					-reproducible: ${it.buildTimestamp.epochSecond}
				"""
			})

			// Do the actual work putting OSGi stuff in the jar.
			doLast(buildAction())
		}
	}

	val projectVersion = version.toString()
	val junit4Min = libs.findVersion("junit4Min").get().requiredVersion
	val instructions = bndInstructions(data, projectVersion, junit4Min)
	// The shadow plugin, if any, adds `shadowJar` later.
	tasks.withType<Jar>().named { it == publishedJar }.configureEach {
		extensions.configure<BundleTaskExtension>(BundleTaskExtension.NAME) { bnd(instructions) }
	}

	// Bnd's Resolve task uses a properties file for its configuration. This
	// task writes out the properties necessary for it to verify the OSGi
	// metadata.
	val javaLibrary = the<JavaLibraryExtension>()
	val osgiProperties = tasks.register<WriteProperties>("osgiProperties") {
		destinationFile.set(layout.buildDirectory.file("verifyOSGiProperties.bndrun"))
		property("-standalone", true)
		property("-runee", Callable { "JavaSE-${javaLibrary.mainJavaVersion.get()}" })
		property("-runrequires", "osgi.identity;filter:='(osgi.identity=${project.name})'")
		property("-runsystempackages", "jdk.internal.misc,sun.misc")
		// API Guardian and JDK JFR should be optional -> instruct resolver to ignore them
		// during resolution. Resolve should still pass.
		property("-runblacklist", "org.apiguardian.api,jdk.jfr")
	}

	val osgiVerification = configurations.dependencyScope("osgiVerification")
	val osgiVerificationClasspath = configurations.resolvable("osgiVerificationClasspath") {
		extendsFrom(configurations.getByName("runtimeClasspath"))
		extendsFrom(osgiVerification.get())
	}

	// Bnd's Resolve task is what verifies that a jar can be used in OSGi and
	// that its metadata is valid. If the metadata is invalid this task will
	// fail.
	val verifyOSGi = tasks.register<Resolve>("verifyOSGi") {
		bndrun.set(osgiProperties.flatMap { it.destinationFile })
		outputBndrun.set(layout.buildDirectory.file("resolvedOSGiProperties.bndrun"))
		isReportOptional = false
		// By default bnd will use jars found in:
		// 1. project.sourceSets.main.runtimeClasspath
		// 2. project.configurations.archives.artifacts.files
		// to validate the metadata.
		// This adds jars defined in `osgiVerification` also so that bnd
		// can use them to validate the metadata without causing those to
		// end up in the dependencies of those projects.
		bundles(osgiVerificationClasspath)
		properties.empty()
	}

	tasks.named("check") {
		dependsOn(verifyOSGi)
	}
}

private fun bndInstructions(osgi: Osgi, version: String, junit4Min: String): String {
	val cleanVersion = "\${version_cleanup;$version}"
	val versionRange = "(version>=$cleanVersion)(!(version>=\${versionmask;+;$cleanVersion}))"
	val imports = osgi.importPackage().orNull.orEmpty() +
		osgi.junit4Packages().orNull.orEmpty().map { "$it;version=\"[$junit4Min,5)\"" } +
		"*"
	val provided = listOfNotNull(
		osgi.providesEngine().orNull?.let {
			"org.junit.platform.engine;org.junit.platform.engine='$it';version:Version=\"$cleanVersion\""
		},
		if (osgi.providesLauncher().get()) {
			"org.junit.platform.launcher;org.junit.platform.launcher='junit-platform-launcher';version:Version=\"$cleanVersion\""
		} else null,
	)
	val required = listOfNotNull(
		osgi.requiresEngine().orNull?.let {
			"org.junit.platform.engine;filter:='(&(org.junit.platform.engine=$it)$versionRange)';effective:=active"
		},
		if (osgi.requiresLauncher().get()) {
			"org.junit.platform.launcher;filter:='(&(org.junit.platform.launcher=junit-platform-launcher)$versionRange)';effective:=active"
		} else null,
	)
	return buildList {
		add("Import-Package: " + imports.joinToString(","))
		if (provided.isNotEmpty()) add("Provide-Capability: " + provided.joinToString(","))
		if (required.isNotEmpty()) add("Require-Capability: " + required.joinToString(","))
		if (!osgi.exportApiGuardian().get()) add("-export-apiguardian:")
		osgi.ignoreExportWarnings().orNull?.forEachIndexed { i, pkg ->
			add("-fixupmessages.export.$i: \"Export $pkg\";is:=ignore")
		}
	}.joinToString("\n")
}
