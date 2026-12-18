package junitbuild.xdl

import JavaLibraryExtension
import aQute.bnd.gradle.BundleTaskExtension
import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import junitbuild.compatibility.BackwardCompatibilityChecksExtension
import junitbuild.eclipse.EclipseConventionsExtension
import junitbuild.extensions.javaModuleName
import junitbuild.java.UpdateJarAction
import junitbuild.javadoc.JavadocConventionsExtension
import junitbuild.metadata.buildMetadata
import net.ltgt.gradle.errorprone.errorprone
import net.ltgt.gradle.nullaway.nullaway
import org.gradle.api.JavaVersion
import org.gradle.api.Project
import org.gradle.api.artifacts.ProjectDependency as GradleProjectDependency
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.javadoc.Javadoc as JavadocTask
import org.gradle.external.javadoc.StandardJavadocDocletOptions
import org.gradle.jvm.toolchain.JavaToolchainService
import org.gradle.kotlin.dsl.configure
import org.gradle.plugins.ide.eclipse.model.Classpath
import org.gradle.plugins.ide.eclipse.model.EclipseModel
import org.gradle.plugins.ide.eclipse.model.SourceFolder
import org.gradle.kotlin.dsl.extra
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.newInstance
import org.gradle.kotlin.dsl.register
import org.gradle.kotlin.dsl.the

// Configures a project from the values of `JvmProject` and of the roots that carry it.
//
// The root's reaction applies the plugins of the project's kind; a block such as `testFixtures {}`
// applies its plugin in its own reaction, which runs after the root's reaction.

internal fun Project.configureJvmProject(data: JvmProject, vararg plugins: String) {
	plugins.forEach(pluginManager::apply)
	data.mainJavaVersion().orNull?.let { the<JavaLibraryExtension>().mainJavaVersion.set(JavaVersion.toVersion(it)) }
	data.testJavaVersion().orNull?.let { the<JavaLibraryExtension>().testJavaVersion.set(JavaVersion.toVersion(it)) }
	data.jmh().orNull?.let { configureJmh(it) }

	data.dependencies().orNull?.let { configureDependencies(it) }

	data.compilerArgs().orNull?.let { args ->
		tasks.named<JavaCompile>("compileJava") { options.compilerArgs.addAll(args) }
	}
	data.testCompilerArgs().orNull?.let { args ->
		tasks.named<JavaCompile>("compileTestJava") { options.compilerArgs.addAll(args) }
	}
	data.nullaway().orNull?.excludedFieldAnnotations()?.orNull?.let { annotations ->
		tasks.named<JavaCompile>("compileJava") {
			options.errorprone.nullaway {
				excludedFieldAnnotations.addAll(annotations)
			}
		}
	}
	data.eclipse().orNull?.hideModularity()?.orNull?.let { hide ->
		the<EclipseConventionsExtension>().hideModularity.set(hide)
	}
	data.eclipse().orNull?.sourceFolderExcludes()?.orNull?.let { excludes ->
		the<EclipseModel>().classpath.file.whenMerged {
			(this as Classpath).entries.filterIsInstance<SourceFolder>().forEach { folder ->
				excludes[folder.path]?.let { folder.excludes.addAll(it) }
			}
		}
	}
}

private fun Project.configureDependencies(deps: Dependencies) {
	mapOf(
		"annotationProcessor" to deps.annotationProcessor(),
		"api" to deps.api(),
		"implementation" to deps.implementation(),
		"compileOnly" to deps.compileOnly(),
		"compileOnlyApi" to deps.compileOnlyApi(),
		"runtimeOnly" to deps.runtimeOnly(),
		"shadowed" to deps.shadowed(),
		"testFixturesApi" to deps.testFixturesApi(),
		"testFixturesImplementation" to deps.testFixturesImplementation(),
		"testImplementation" to deps.testImplementation(),
		"testCompileOnly" to deps.testCompileOnly(),
		"testRuntimeOnly" to deps.testRuntimeOnly(),
		"testAnnotationProcessor" to deps.testAnnotationProcessor(),
		"osgiVerification" to deps.osgiVerification(),
		"jmh" to deps.jmh(),
	).forEach { (configuration, notations) -> addDependencies(configuration, notations) }
}

internal fun Project.configureLibrary(data: JunitLibrary) {
	val shadow = data.shadow().orNull
	val plugins = listOfNotNull("junitbuild.java-library-conventions", shadow?.let { "junitbuild.shadow-conventions" })
	configureJvmProject(data, *plugins.toTypedArray())
	description = data.description().get()

	if (!data.backwardCompatibilityChecks().get()) {
		the<BackwardCompatibilityChecksExtension>().enabled.set(false)
	}
	data.javadoc().orNull?.extraModuleReferences()?.orNull?.let { paths ->
		the<JavadocConventionsExtension>().addExtraModuleReferences(
			*paths.map { dependencies.project(mapOf("path" to it)) as GradleProjectDependency }.toTypedArray()
		)
	}
	shadow?.let { configureShadow(it) }
	data.osgi().orNull?.let { osgi ->
		val publishedJar = if (shadow != null) "shadowJar" else "jar"
		val projectVersion = version.toString()
		val junit4Min = libs.findVersion("junit4Min").get().requiredVersion
		tasks.named<Jar>(publishedJar) {
			val instructions = bndInstructions(osgi, projectVersion, junit4Min, extra)
			extensions.configure<BundleTaskExtension> { bnd(instructions) }
		}
	}
	data.manifest().orNull?.let { attributes ->
		tasks.named<Jar>("jar") { manifest.attributes(attributes) }
	}
	data.codeCoverageExcludes().orNull?.let { excludes ->
		tasks.named<Jar>("codeCoverageClassesJar") { exclude(excludes) }
	}
}

private fun Project.configureShadow(data: Shadow) {
	val shadowJar = tasks.named<ShadowJar>("shadowJar")
	data.excludes().orNull?.let { excludes -> shadowJar.configure { exclude(excludes) } }
	data.relocations().orNull?.forEach { (from, to) -> shadowJar.configure { relocate(from, to) } }
	data.extractedLicenses().orNull?.takeIf { it.isNotEmpty() }?.let { files ->
		val extractLicenses = tasks.register<Sync>("extractLicenses") {
			val elements = configurations.named("shadowedClasspath").flatMap { it.elements }
			files.forEach { file ->
				val jarName = file.jar().get()
				val name = file.name().get()
				from(zipTree(elements.map { it.single { element -> element.asFile.name.contains(jarName) } })) {
					include(file.path().get())
					rename { name }
				}
			}
			into(layout.buildDirectory.dir("licenses"))
		}
		shadowJar.configure { from(extractLicenses) }
	}
	data.licenses().orNull?.let { licenses ->
		shadowJar.configure {
			from(projectDir) {
				include(licenses)
				into("META-INF")
			}
		}
	}
	data.readsModules().orNull?.takeIf { it.isNotEmpty() }?.let { modules -> readModules(modules) }
	data.mainClass().orNull?.let { mainClass ->
		val launcher = the<JavaToolchainService>().launcherFor(the<JavaPluginExtension>().toolchain)
		shadowJar.configure {
			doLast(objects.newInstance<UpdateJarAction>().apply {
				javaLauncher.set(launcher)
				date.set(buildMetadata.map { it.buildTimestamp })
				args.addAll(
					"--file", archiveFile.get().asFile.absolutePath,
					"--main-class", mainClass,
				)
			})
		}
	}
	if (data.mergeServiceFiles().get()) {
		shadowJar.configure { mergeServiceFiles() }
	}
}

// Lets the main code and its Javadoc read the modules of shaded libraries.
private fun Project.readModules(modules: List<String>) {
	val moduleName = javaModuleName
	tasks.named<JavaCompile>("compileJava") {
		modules.forEach { module ->
			options.compilerArgs.addAll(listOf("--add-modules", module, "--add-reads", "$moduleName=$module"))
		}
	}
	tasks.named<JavadocTask>("javadoc") {
		(options as StandardJavadocDocletOptions).apply {
			if (modules.size == 1) {
				addStringOption("-add-modules", modules.single())
				addStringOption("-add-reads", "$moduleName=${modules.single()}")
			} else {
				addMultilineMultiValueOption("-add-modules").setValue(modules.map { listOf(it) })
				addMultilineMultiValueOption("-add-reads").setValue(modules.map { listOf("$moduleName=$it") })
			}
		}
	}
}

private fun bndInstructions(osgi: Osgi, version: String, junit4Min: String, extra: org.gradle.api.plugins.ExtraPropertiesExtension): String {
	val macros = mapOf(
		"\${importAPIGuardian}" to extra["importAPIGuardian"].toString(),
		"\${importJSpecify}" to extra["importJSpecify"].toString(),
		"\${importCommonsLogging}" to extra["importCommonsLogging"].toString(),
		"\${junit4Min}" to junit4Min,
	)
	fun expand(entry: String) = macros.entries.fold(entry) { result, (macro, value) -> result.replace(macro, value) }

	val cleanVersion = "\${version_cleanup;$version}"
	val versionRange = "(version>=$cleanVersion)(!(version>=\${versionmask;+;$cleanVersion}))"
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
		osgi.importPackage().orNull?.let { entries ->
			add("Import-Package: " + (entries.map(::expand) + "*").joinToString(","))
		}
		if (provided.isNotEmpty()) add("Provide-Capability: " + provided.joinToString(","))
		if (required.isNotEmpty()) add("Require-Capability: " + required.joinToString(","))
		osgi.instructions().orNull?.let { addAll(it) }
	}.joinToString("\n")
}
