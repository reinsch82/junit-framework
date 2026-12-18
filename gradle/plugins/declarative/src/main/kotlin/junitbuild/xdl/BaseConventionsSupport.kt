package junitbuild.xdl

import License
import buildparameters.BuildParametersExtension
import com.diffplug.gradle.spotless.SpotlessExtension
import com.diffplug.spotless.LineEnding
import junitbuild.eclipse.EclipseConventionsExtension
import junitbuild.extensions.dependencyFromLibs
import junitbuild.extensions.isMavenized
import junitbuild.extensions.requiredVersionFromLibs
import net.ltgt.gradle.errorprone.errorprone
import net.ltgt.gradle.nullaway.nullaway
import org.gradle.api.InvalidUserDataException
import org.gradle.api.JavaVersion
import org.gradle.api.Project
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.attributes.LibraryElements
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.plugins.quality.Checkstyle
import org.gradle.api.plugins.quality.CheckstyleExtension
import org.gradle.api.reporting.ReportingExtension
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.compile.GroovyCompile
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.testing.Test
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JavaToolchainService
import org.gradle.jvm.toolchain.JvmImplementation
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.create
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.register
import org.gradle.kotlin.dsl.the
import org.gradle.kotlin.dsl.withType
import org.gradle.plugins.ide.eclipse.model.Classpath
import org.gradle.plugins.ide.eclipse.model.EclipseModel
import org.gradle.plugins.ide.eclipse.model.Library
import org.gradle.plugins.ide.eclipse.model.ProjectDependency
import org.gradle.plugins.ide.eclipse.model.SourceFolder
import org.gradle.testing.jacoco.plugins.JacocoPluginExtension
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import org.gradle.testing.jacoco.tasks.JacocoCoverageVerification
import org.gradle.testing.jacoco.tasks.JacocoReport
import org.gradle.api.reporting.ReportSpec
import org.gradle.testing.jacoco.plugins.JacocoCoverageReport

// The conventions that the Java projects, the BOM and the root project share: the Java toolchain,
// Spotless, Eclipse, Checkstyle, JaCoCo and Error Prone.

/** Runs [action] once per project, so that a function can be called again, as a plugin can be applied again. */
private fun Project.once(name: String, action: () -> Unit) {
	val key = "junitbuild.conventions.$name"
	val extra = extensions.extraProperties
	if (!extra.has(key)) {
		extra.set(key, true)
		action()
	}
}

/** Eclipse, the Java toolchain and Spotless, for every project. */
internal fun Project.applyBaseConventions() = once("base") {
	pluginManager.apply("eclipse")
	applyToolchainConventions()
	applySpotlessConventions()
}

/** The Java toolchain, by default Java 25. The build parameters choose another version or a J9 JDK. */
private fun Project.applyToolchainConventions() = once("toolchain") {
	pluginManager.apply("junitbuild.build-parameters")
	val buildParameters = the<BuildParametersExtension>()

	pluginManager.withPlugin("java") {
		val defaultLanguageVersion = JavaLanguageVersion.of(25)
		val javaLanguageVersion = buildParameters.javaToolchain.version.map { JavaLanguageVersion.of(it) }.getOrElse(defaultLanguageVersion)
		val jvmImplementation = buildParameters.javaToolchain.implementation.map {
			when (it) {
				"j9" -> JvmImplementation.J9
				else -> throw InvalidUserDataException("Unsupported JDK implementation: $it")
			}
		}.getOrElse(JvmImplementation.VENDOR_SPECIFIC)

		val extension = the<JavaPluginExtension>()
		val javaToolchainService = the<JavaToolchainService>()

		extension.toolchain {
			languageVersion.set(javaLanguageVersion)
			implementation.set(jvmImplementation)
		}

		pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
			configure<org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension> {
				jvmToolchain {
					languageVersion.set(javaLanguageVersion)
				}
			}
		}

		tasks.withType<JavaExec>().configureEach {
			javaLauncher.set(javaToolchainService.launcherFor(extension.toolchain))
			if (javaLanguageVersion != defaultLanguageVersion) {
				// Track exact version of Java to detect changes in behavior between EA builds sooner
				inputs.property("javaRuntimeVersion", javaLauncher.get().metadata.javaRuntimeVersion)
			}
		}

		tasks.withType<Test>().configureEach {
			if (javaLanguageVersion != defaultLanguageVersion) {
				// Track exact version of Java to detect changes in behavior between EA builds sooner
				inputs.property("javaRuntimeVersion", javaLauncher.get().metadata.javaRuntimeVersion)
			}
		}

		tasks.withType<JavaCompile>().configureEach {
			outputs.cacheIf { javaLanguageVersion == defaultLanguageVersion }
			doFirst {
				if (options.release.orNull == 8 && javaLanguageVersion.asInt() >= 20) {
					options.compilerArgs.add(
						"-Xlint:-options" // see https://github.com/junit-team/junit-framework/issues/3029
					)
				}
			}
		}

		tasks.withType<GroovyCompile>().configureEach {
			javaLauncher.set(javaToolchainService.launcherFor {
				// Groovy does not yet support JDK 19, see https://issues.apache.org/jira/browse/GROOVY-10569
				languageVersion.set(defaultLanguageVersion)
			})
		}

		if (javaLanguageVersion.asInt() >= 28) {
			tasks.withType<Checkstyle>().configureEach {
				javaLauncher.set(javaToolchainService.launcherFor {
					// Gradle's process-isolated workers fail on JDK 28, see https://github.com/gradle/gradle/issues/39837
					languageVersion.set(defaultLanguageVersion)
				})
			}
		}
	}
}

/** The formats that Spotless checks: Markdown, YAML, and the Java, Kotlin and Groovy code. */
private fun Project.applySpotlessConventions() = once("spotless") {
	pluginManager.apply("com.diffplug.spotless")
	pluginManager.apply("junitbuild.license")

	configure<SpotlessExtension> {

		format("markdown") {
			target("*.md", "src/**/*.md")
			trimTrailingWhitespace()
			endWithNewline()
		}

		pluginManager.withPlugin("java") {

			val license = project.the<License>()
			val configDir = layout.settingsDirectory.dir("gradle/config/eclipse")
			val importOrderConfigFile = configDir.file("junit-eclipse.importorder")
			val javaFormatterConfigFile = configDir.file("junit-eclipse-formatter-settings.xml")

			java {
				targetExclude("**/module-info.java", "**/package-info.java")
				licenseHeaderFile(license.headerFile, "(package|import) ")
				importOrderFile(importOrderConfigFile)
				val fullVersion = requiredVersionFromLibs("eclipse")
				val majorMinorVersion = "([0-9]+\\.[0-9]+).*".toRegex().matchEntire(fullVersion)!!.let { it.groups[1]!!.value }
				eclipse(majorMinorVersion).configFile(javaFormatterConfigFile)
				trimTrailingWhitespace()
				endWithNewline()
			}

			format("moduleAndPackageInfo") {
				target(fileTree(layout.projectDirectory.dir("src/main/java")) {
					include("module-info.java", "**/package-info.java")
				})
				licenseHeaderFile(license.headerFile, "((/(//|\\*\\*))|((open )?module )|package|@.+)")
				trimTrailingWhitespace()
				endWithNewline()
				leadingSpacesToTabs()
			}
		}

		pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
			val license = project.the<License>()
			kotlin {
				targetExclude("**/src/test/resources/**")
				ktlint(requiredVersionFromLibs("ktlint"))
				licenseHeaderFile(license.headerFile)
				trimTrailingWhitespace()
				endWithNewline()
				toggleOffOn("formatter:off", "formatter:on")
			}
		}

		pluginManager.withPlugin("groovy") {
			val license = project.the<License>()
			groovy {
				licenseHeaderFile(license.headerFile)
				trimTrailingWhitespace()
				endWithNewline()
			}
		}

		yaml {
			target("*.yaml", "*.yml")
			trimTrailingWhitespace()
			endWithNewline()
		}

		// Explicitly configure line endings to avoid Spotless to search for .gitattributes file
		// see https://github.com/gradle/gradle/issues/25469#issuecomment-3444231151
		lineEndings = LineEnding.UNIX
	}
}

/** Checkstyle, with the rules in `gradle/config/checkstyle`. `check` runs every Checkstyle task. */
internal fun Project.applyCheckstyleConventions() = once("checkstyle") {
	pluginManager.apply("base")
	pluginManager.apply("checkstyle")

	dependencies.constraints.add("checkstyle", "org.apache.commons:commons-lang3") {
		version {
			require("3.22.0")
		}
		because("Workaround for CVE-2025-48924")
	}
	dependencies.constraints.add("checkstyle", "org.codehaus.plexus:plexus-utils") {
		version {
			require("4.3.0")
		}
		because("Workaround for CVE-2025-67030")
	}
	dependencies.constraints.add("checkstyle", "com.google.guava:guava") {
		version {
			require("33.7.2-jre")
		}
		because("Workaround for CVE-2026-102554")
	}

	the<CheckstyleExtension>().apply {
		toolVersion = requiredVersionFromLibs("checkstyle")
		configDirectory.set(layout.settingsDirectory.dir("gradle/config/checkstyle"))
	}

	val checkstyleTasks = tasks.withType<Checkstyle>()
	tasks.named("check") {
		dependsOn(checkstyleTasks)
	}
}

/** The task `checkstyleNohttp`, which checks every file of the build for `http://` URLs. */
internal fun Project.applyCheckstyleNohttp() = once("checkstyleNohttp") {
	applyCheckstyleConventions()

	dependencies.add("checkstyle", dependencyFromLibs("nohttp-checkstyle"))
	dependencies.constraints.add("checkstyle", "com.puppycrawl.tools:checkstyle") {
		version {
			require(requiredVersionFromLibs("checkstyle"))
		}
	}
	dependencies.constraints.add("checkstyle", "ch.qos.logback:logback-classic") {
		version {
			require("1.6.8")
		}
		because("Workaround for CVE-2026-10532")
	}
	dependencies.constraints.add("checkstyle", "org.codehaus.plexus:plexus-utils") {
		version {
			require("4.3.0")
		}
		because("Workaround for CVE-2025-67030")
	}

	val checkstyleClasspath = files(configurations.named("checkstyle"))
	val rules = resources.text.fromFile(the<CheckstyleExtension>().configDirectory.file("checkstyleNohttp.xml"))
	val sources = fileTree(layout.projectDirectory) {
		exclude(".git/**", "**/.gradle/**")
		exclude(".idea/**", "**/.settings/**", "**/.classpath", "**/.project")
		exclude("**/*.class")
		exclude("**/*.hprof")
		exclude("**/*.jar")
		exclude("**/*.jpg", "**/*.png")
		exclude("**/*.jks")
		exclude("**/build/**")
		exclude("**/.kotlin")
		exclude("**/node_modules/**")
	}
	tasks.register<Checkstyle>("checkstyleNohttp") {
		group = "verification"
		description = "Checks for illegal uses of http://"
		classpath = checkstyleClasspath
		config = rules
		source = sources
	}
}

/**
 * The Eclipse project files: Java 25 with `--release` and `-parameters`, no entries for missing
 * libraries, and, unless the extension `eclipseConventions` says otherwise, no modules.
 */
internal fun Project.applyEclipseConventions() = once("eclipse") {
	pluginManager.apply("eclipse")

	val extension = extensions.create<EclipseConventionsExtension>("eclipseConventions").apply {
		hideModularity.convention(true)
	}

	the<EclipseModel>().apply {
		jdt {
			sourceCompatibility = JavaVersion.VERSION_25
			targetCompatibility = JavaVersion.VERSION_25
			// Disable deprecation warning for now (will probably have to removed for Gradle 10)
			@Suppress("DEPRECATION")
			file {
				// Set properties for org.eclipse.jdt.core.prefs
				withProperties {
					// Configure Eclipse projects with -release compiler flag.
					setProperty("org.eclipse.jdt.core.compiler.release", "enabled")
					// Configure Eclipse projects with -parameters compiler flag.
					setProperty("org.eclipse.jdt.core.compiler.codegen.methodParameters", "generate")
				}
			}
		}
		classpath.file.whenMerged {
			this as Classpath
			// Remove classpath entries for non-existent libraries added by various
			// plugins, such as "junit-jupiter-api/build/classes/kotlin/testFixtures".
			entries.removeIf { it is Library && !file(it.path).exists() }
			// Remove classpath entries for the code generator model used by the
			// Java Template Engine (JTE) which is used to generate the JRE enum and
			// dependent tests.
			entries.removeIf { it is ProjectDependency && it.path.equals("/code-generator-model") }
			// Remove classpath entries for anything used by the Gradle Wrapper.
			entries.removeIf { it is Library && it.path.contains("gradle/wrapper") }
			if (extension.hideModularity.get()) {
				entries.filterIsInstance<SourceFolder>().forEach {
					it.excludes.add("**/module-info.java")
				}
				entries.filterIsInstance<ProjectDependency>().forEach {
					it.entryAttributes.remove("module")
				}
				entries.filterIsInstance<Library>().forEach {
					it.entryAttributes.remove("module")
				}
			}
		}
	}
}

/** JaCoCo, with the version of the catalog. The build parameters turn the reports on. */
private fun Project.applyJacocoConventions() = once("jacoco") {
	pluginManager.apply("jacoco")
	pluginManager.apply("junitbuild.build-parameters")
	val buildParameters = the<BuildParametersExtension>()

	the<JacocoPluginExtension>().toolVersion = requiredVersionFromLibs("jacoco")

	tasks.withType<JacocoReport>().configureEach {
		enabled = buildParameters.testing.enableJaCoCo
	}
}

/**
 * The coverage of a Java project. The variant `codeCoverageReportClasses` holds the classes of the
 * published jar, for the report of the root project.
 */
internal fun Project.applyJacocoJavaConventions() = once("jacocoJava") {
	pluginManager.apply("java")
	pluginManager.apply("junitbuild.build-parameters")
	applyJacocoConventions()
	val buildParameters = the<BuildParametersExtension>()

	tasks.withType<Test>().configureEach {
		extensions.configure<JacocoTaskExtension> {
			isEnabled = buildParameters.testing.enableJaCoCo
		}
	}

	val jar = tasks.named<Jar>("jar")
	val published = isMavenized
	val codeCoverageClassesJar = tasks.register<Jar>("codeCoverageClassesJar") {
		from(jar.map { zipTree(it.archiveFile) })
		archiveClassifier.set("jacoco")
		enabled = published
		duplicatesStrategy = DuplicatesStrategy.INCLUDE
	}

	configurations.consumable("codeCoverageReportClasses") {
		attributes {
			attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements::class.java, LibraryElements.CLASSES))
		}
		outgoing.artifact(codeCoverageClassesJar)
	}
}

/** The coverage report of the root project, `jacocoRootReport`, over all published libraries. */
internal fun Project.applyJacocoAggregationConventions() = once("jacocoAggregation") {
	applyJacocoConventions()
	pluginManager.apply("jacoco-report-aggregation")
	val buildParameters = the<BuildParametersExtension>()

	val jacocoRootReport = the<ReportingExtension>().reports.create<JacocoCoverageReport>("jacocoRootReport") {
		testSuiteName.set("test")
	}

	val classesView = configurations.getByName("aggregateCodeCoverageReportResults").incoming.artifactView {
		withVariantReselection() // Required to ensure the transformed classes are selected
		componentFilter { it is ProjectComponentIdentifier }
		attributes {
			attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements::class.java, LibraryElements.CLASSES))
		}
	}

	val reportTask = tasks.named<JacocoReport>(jacocoRootReport.reportTask.name)
	val jacocoRootCoverageVerification = tasks.register<JacocoCoverageVerification>("jacocoRootCoverageVerification") {
		enabled = !buildParameters.junit.develocity.predictiveTestSelection.enabled
		executionData.from(reportTask.map { it.executionData })
		classDirectories.from(reportTask.map { it.classDirectories })
		sourceDirectories.from(reportTask.map { it.sourceDirectories })
		violationRules {
			rule {
				limit {
					// In order to detect problems with coverage aggregation, we require a minimum coverage percentage
					minimum = "0.90".toBigDecimal()
				}
			}
		}
	}
	reportTask.configure {
		// Override to restore behavior of pre-8.2.1 Gradle (see https://github.com/gradle/gradle/issues/25618)
		classDirectories.setFrom(classesView.files)
		finalizedBy(jacocoRootCoverageVerification)
	}
}

/** Error Prone and NullAway on the main code; NullAway also on the tests. A J9 JDK turns them off. */
internal fun Project.applyErrorProneConventions() = once("errorProne") {
	pluginManager.apply("java-library")
	pluginManager.apply("net.ltgt.errorprone")
	pluginManager.apply("net.ltgt.nullaway")

	dependencies.add("errorprone", dependencyFromLibs("error-prone-contrib"))
	dependencies.add("errorprone", dependencyFromLibs("error-prone-core"))
	dependencies.add("errorprone", dependencyFromLibs("nullaway"))

	val java = the<JavaPluginExtension>()
	tasks.withType<JavaCompile>().configureEach {
		options.errorprone {
			val shouldDisableErrorProne = java.toolchain.implementation.orNull == JvmImplementation.J9
			if (name == "compileJava" && !shouldDisableErrorProne) {
				disable(
					"AnnotateFormatMethod", // We don`t want to use ErrorProne's annotations.
					"BadImport", // This check is opinionated wrt. which method names it considers unsuitable for import which includes a few of our own methods in `ReflectionUtils` etc.
					"DoNotCallSuggester", // We don`t want to use ErrorProne's annotations.
					"ImmutableEnumChecker", // We don`t want to use ErrorProne's annotations.
					"InlineMeSuggester", // We don`t want to use ErrorProne's annotations.
					"MissingSummary", // Produces a lot of findings that we consider to be false positives, for example for package-private classes and methods.
					"StringSplitter", // We don`t want to use Guava.
					"UnnecessaryLambda", // The findings of this check are subjective because a named constant can be more readable in many cases.
					// picnic (https://error-prone.picnic.tech)
					"ConstantNaming",
					"DirectReturn", // We don`t want to use this: https://github.com/junit-team/junit-framework/pull/5006#discussion_r2403984446
					"FormatStringConcatenation",
					"IdentityConversion",
					"LexicographicalAnnotationAttributeListing", // We don`t want to use this: https://github.com/junit-team/junit-framework/pull/5043#pullrequestreview-3330615838
					"LexicographicalAnnotationListing",
					"MissingTestCall",
					"NestedOptionals",
					"NonStaticImport",
					"OptionalOrElseGet",
					"PrimitiveComparison",
					"StaticImport",
					"TimeZoneUsage",
				)
				error(
					"CanonicalAnnotationSyntax",
					"IsInstanceLambdaUsage",
					"PackageLocation",
					"RedundantStringConversion",
					"RedundantStringEscape",
				)
			} else {
				disableAllChecks.set(true)
			}
			nullaway {
				if (shouldDisableErrorProne) {
					disable()
				} else {
					error()
				}
				onlyNullMarked.set(true)
				jspecifyMode.set(true)
				checkContracts.set(true)
				suppressionNameAliases.add("DataFlowIssue")
			}
		}
	}

	tasks.withType<JavaCompile>().named { it.startsWith("compileTest") }.configureEach {
		options.errorprone.nullaway {
			handleTestAssertionLibraries.set(true)
			excludedFieldAnnotations.addAll(
				"org.junit.jupiter.params.Parameter",
				"org.junit.runners.Parameterized.Parameter",
			)
		}
	}
}
