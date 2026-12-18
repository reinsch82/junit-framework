package junitbuild.xdl

import JavaLibraryExtension
import com.github.jengelman.gradle.plugins.shadow.ShadowExtension
import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import junitbuild.compatibility.BackwardCompatibilityChecksExtension
import junitbuild.eclipse.EclipseConventionsExtension
import junitbuild.extensions.isMavenized
import junitbuild.extensions.javaModuleName
import junitbuild.java.UpdateJarAction
import junitbuild.javadoc.JavadocConventionsExtension
import junitbuild.metadata.buildMetadata
import net.ltgt.gradle.errorprone.errorprone
import net.ltgt.gradle.nullaway.nullaway
import org.gradle.api.JavaVersion
import org.gradle.api.Project
import org.gradle.api.artifacts.ProjectDependency as GradleProjectDependency
import org.gradle.api.file.DuplicatesStrategy as GradleDuplicatesStrategy
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.plugins.quality.Checkstyle
import org.gradle.api.tasks.SourceSetContainer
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
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.newInstance
import org.gradle.kotlin.dsl.register
import org.gradle.kotlin.dsl.the
import org.gradle.kotlin.dsl.withType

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

	data.disabledWarnings().orNull?.let { warnings ->
		tasks.named<JavaCompile>("compileJava") { options.compilerArgs.add(lintOption(warnings)) }
	}
	data.testDisabledWarnings().orNull?.let { warnings ->
		tasks.named<JavaCompile>("compileTestJava") { options.compilerArgs.add(lintOption(warnings)) }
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
	applyJavaConventions()
	if (isMavenized) {
		configurePublishedLibrary(data, if (shadow != null) "shadowJar" else "jar")
	}
	addLicenseFiles()
	shadow?.let { applyShadowConventions() }
	configureJvmProject(data)
	description = data.description().get()

	if (!data.backwardCompatibilityChecks().get()) {
		the<BackwardCompatibilityChecksExtension>().enabled.set(false)
	}
	data.javadoc().orNull?.extraModuleReferences()?.orNull?.let { paths ->
		the<JavadocConventionsExtension>().addExtraModuleReferences(
			*paths.map { dependencies.project(mapOf("path" to it)) as GradleProjectDependency }.toTypedArray()
		)
	}
	shadow?.let { configureShadow(it, data.mainClass().orNull) }
	val attributes = listOfNotNull(
		data.automaticModuleName().orNull?.let { "Automatic-Module-Name" to it },
		data.mainClass().orNull?.let { "Main-Class" to it },
	).toMap()
	if (attributes.isNotEmpty()) {
		tasks.named<Jar>("jar") { manifest.attributes(attributes) }
	}
	data.codeCoverageExcludes().orNull?.let { excludes ->
		tasks.named<Jar>("codeCoverageClassesJar") { exclude(excludes) }
	}
}

/**
 * Adds the license and the notice of JUnit to `META-INF` of every jar. The jars of a published
 * library list them last, after `package-list` in the Javadoc jar.
 */
internal fun Project.addLicenseFiles() {
	val rootDir = rootDir
	tasks.withType<Jar>().configureEach {
		from(rootDir) {
			include("LICENSE.md")
			into("META-INF")
		}
		from(rootDir) {
			include("NOTICE.md")
			rename {
				"LICENSE-notice.md"
			}
			into("META-INF")
		}
	}
}

/**
 * Makes the shadow jar the published jar of a library. Its dependencies in `shadowed` go into the
 * jar, and the jar keeps the module descriptor of the library.
 */
private fun Project.applyShadowConventions() {
	pluginManager.apply("com.gradleup.shadow")

	val shadowed = configurations.dependencyScope("shadowed")
	val shadowedClasspath = configurations.resolvable("shadowedClasspath") {
		extendsFrom(shadowed.get())
	}
	val shadowJar = tasks.named<ShadowJar>("shadowJar")

	listOf("apiElements", "runtimeElements").forEach {
		configurations.named(it) {
			outgoing {
				artifacts.clear()
				artifact(shadowJar) {
					classifier = ""
				}
			}
		}
	}
	configurations.named("compileClasspath") {
		extendsFrom(shadowed.get())
	}

	the<ShadowExtension>().addShadowVariantIntoJavaComponent.set(false)

	tasks.named<JavadocTask>("javadoc") {
		classpath += shadowedClasspath.get()
	}
	tasks.named<Checkstyle>("checkstyleMain") {
		classpath += shadowedClasspath.get()
	}
	val mainClassesDirs = the<SourceSetContainer>().named("main").map { it.output.classesDirs }
	shadowJar.configure {
		configurations.set(listOf(shadowedClasspath.get()))
		exclude("META-INF/maven/**")

		excludes.remove("module-info.class")
		from(mainClassesDirs) {
			include("module-info.class")
		}

		duplicatesStrategy = GradleDuplicatesStrategy.FAIL
		filesMatching("module-info.class") {
			duplicatesStrategy = GradleDuplicatesStrategy.EXCLUDE
		}

		archiveClassifier.set("")
		addMultiReleaseAttribute.set(false)
		failOnDuplicateEntries.set(true)
	}
	tasks.named<Jar>("jar") {
		dependsOn(shadowJar)
		enabled = false
	}
	tasks.named<Jar>("codeCoverageClassesJar") {
		from(shadowJar.map { zipTree(it.archiveFile) })
		exclude("**/shadow/**")
	}
}

/** The `-Xlint` option that turns off [warnings], such as `-Xlint:-module,-processing`. */
internal fun lintOption(warnings: List<CompilerWarning>) = "-Xlint:" + warnings.joinToString(",") { "-$it" }

private fun Project.configureShadow(data: Shadow, mainClass: String?) {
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
	// The `jar` tool records the main class in the module descriptor.
	mainClass?.takeIf { file("src/main/java/module-info.java").exists() }?.let { mainClass ->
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
