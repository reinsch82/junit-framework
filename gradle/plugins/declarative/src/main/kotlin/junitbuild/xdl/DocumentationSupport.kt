package junitbuild.xdl

import buildparameters.BuildParametersExtension
import com.diffplug.gradle.spotless.SpotlessExtension
import io.freefair.gradle.plugins.plantuml.PlantumlTask
import io.spring.gradle.antora.GenerateAntoraYmlTask
import junitbuild.antora.AntoraConfiguration
import junitbuild.documentation.GenerateConfigurationParametersLists
import junitbuild.exec.CaptureJavaExecOutput
import junitbuild.exec.ClasspathSystemPropertyProvider
import junitbuild.exec.GenerateStandaloneConsoleLauncherShadowedArtifactsFile
import junitbuild.exec.RunConsoleLauncher
import junitbuild.extensions.isSnapshot
import junitbuild.extensions.javaModuleName
import junitbuild.extensions.mavenizedProjects
import junitbuild.extensions.modularProjects
import junitbuild.extensions.requiredVersionFromLibs
import junitbuild.javadoc.GenerateJavadoc
import junitbuild.javadoc.VersionNumber
import junitbuild.javadoc.addStylesheet
import junitbuild.javadoc.linkOffline
import junitbuild.javadoc.moduleSourcePath
import junitbuild.javadoc.overview
import junitbuild.javadoc.since
import junitbuild.metadata.buildMetadata
import org.gradle.api.JavaVersion
import org.gradle.api.Project
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.attributes.Bundling
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.LibraryElements
import org.gradle.api.attributes.Usage
import org.gradle.api.attributes.VerificationType
import org.gradle.api.plugins.quality.Checkstyle
import org.gradle.api.plugins.quality.CheckstyleExtension
import org.gradle.api.tasks.Copy
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.PathSensitivity.RELATIVE
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.register
import org.gradle.kotlin.dsl.the
import org.gradle.process.CommandLineArgumentProvider
import java.nio.file.Files
import kotlin.io.path.writeLines

/**
 * The documentation: the aggregated Javadoc, the inputs of the user guide that Antora builds, the
 * tests of its examples, run with the console launcher too, and the files for the attestation of
 * the published jars.
 */
internal fun Project.configureDocumentation() {
	pluginManager.apply("io.freefair.plantuml")
	pluginManager.apply("junitbuild.antora-conventions")
	pluginManager.apply("junitbuild.build-parameters")
	pluginManager.apply("java-library")
	pluginManager.apply("checkstyle")
	pluginManager.apply("com.diffplug.spotless")

	val generateOpenTestHtmlReport = tasks.named<JavaExec>("generateOpenTestHtmlReport")
	val buildParameters = the<BuildParametersExtension>()
	val sourceSets = the<SourceSetContainer>()
	val antoraSiteDir = the<AntoraConfiguration>().siteDir
	val checkstyleConfigDirectory = the<CheckstyleExtension>().configDirectory

	val apiReport = configurations.dependencyScope("apiReport")
	val apiReportClasspath = configurations.resolvable("apiReportClasspath") {
		extendsFrom(apiReport.get())
	}
	val standaloneConsoleLauncher = configurations.dependencyScope("standaloneConsoleLauncher")
	val standaloneConsoleLauncherClasspath = configurations.resolvable("standaloneConsoleLauncherClasspath") {
		extendsFrom(standaloneConsoleLauncher.get())
	}
	val attestation = configurations.dependencyScope("attestation")
	val attestationClasspath = configurations.resolvable("attestationClasspath") {
		extendsFrom(attestation.get())
		isTransitive = false
	}
	val javadocSource = configurations.dependencyScope("javadocSource")
	val allJavadocSinceValuesClasspath = configurations.resolvable("allJavadocSinceValuesClasspath") {
		extendsFrom(javadocSource.get())
		attributes {
			attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements::class.java, "javadoc-since-values"))
		}
	}
	val javadocSourcePath = configurations.resolvable("javadocSourcePath") {
		extendsFrom(javadocSource.get())
		isTransitive = false
		attributes {
			attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category::class.java, Category.VERIFICATION))
			attribute(VerificationType.VERIFICATION_TYPE_ATTRIBUTE, objects.named(VerificationType::class.java, VerificationType.MAIN_SOURCES))
		}
	}
	val javadocClasspath = configurations.dependencyScope("javadocClasspath")
	val javadocApiClasspath = configurations.resolvable("javadocApiClasspath") {
		extendsFrom(javadocClasspath.get())
		attributes {
			attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, Usage.JAVA_API))
			attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category::class.java, Category.LIBRARY))
			attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements::class.java, LibraryElements.JAR))
			attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling::class.java, Bundling.EXTERNAL))
		}
	}
	val javadocRuntimeClasspath = configurations.resolvable("javadocRuntimeClasspath") {
		extendsFrom(javadocClasspath.get())
		attributes {
			attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, Usage.JAVA_RUNTIME))
			attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category::class.java, Category.LIBRARY))
			attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements::class.java, LibraryElements.JAR))
			attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling::class.java, Bundling.EXTERNAL))
		}
	}
	val tools = sourceSets.create("tools")

	val deps = dependencies
	// Pull in all "modular projects" to ensure that they are included
	// in reports generated by the ApiReportGenerator and GenerateConfigurationParametersLists
	modularProjects.forEach { deps.add("apiReport", it) }

	modularProjects.forEach {
		deps.add("javadocSource", it)
		deps.add("javadocClasspath", it)
	}

	// Pull in all "mavenized projects" to ensure that they are included
	// in the generation of build provenance attestation.
	mavenizedProjects.forEach { deps.add("attestation", it) }

	deps.add("standaloneConsoleLauncher", deps.project(mapOf("path" to ":junit-platform-console-standalone")))

	val snapshot = version.isSnapshot()
	val releaseBranch = if (snapshot) "HEAD" else "r${version}"
	val replaceCurrentDocs = buildParameters.documentation.replaceCurrentDocs
	val ota4jDocVersion = requiredVersionFromLibs("opentest4j").let { if (it.isSnapshot()) "snapshot" else it }
	val apiGuardianDocVersion = requiredVersionFromLibs("apiguardian").let { if (it.isSnapshot()) "snapshot" else it }

	val generatedAsciiDocPath = layout.buildDirectory.dir("generated/asciidoc")
	val consoleLauncherOptionsFile = generatedAsciiDocPath.map { it.file("console-launcher-options.txt") }
	val consoleLauncherDiscoverOptionsFile = generatedAsciiDocPath.map { it.file("console-launcher-discover-options.txt") }
	val consoleLauncherExecuteOptionsFile = generatedAsciiDocPath.map { it.file("console-launcher-execute-options.txt") }
	val consoleLauncherEnginesOptionsFile = generatedAsciiDocPath.map { it.file("console-launcher-engines-options.txt") }
	val experimentalApisTableFile = generatedAsciiDocPath.map { it.file("experimental-apis-table.adoc") }
	val deprecatedApisTableFile = generatedAsciiDocPath.map { it.file("deprecated-apis-table.adoc") }
	val maintainedApisTableFile = generatedAsciiDocPath.map { it.file("maintained-apis-table.adoc") }
	val standaloneConsoleLauncherShadowedArtifactsFile = generatedAsciiDocPath.map { it.file("console-launcher-standalone-shadowed-artifacts.adoc") }

	val jdkJavadocBaseUrl = "https://docs.oracle.com/en/java/javase/${JavaVersion.current().majorVersion}/docs/api"
	val elementListsDir = layout.buildDirectory.dir("elementLists")
	val externalModulesWithoutModularJavadoc = mapOf(
			"org.apiguardian.api" to "https://apiguardian-team.github.io/apiguardian/docs/$apiGuardianDocVersion/api/",
			"org.assertj.core" to "https://docs.assertj.dev/assertj-core/${requiredVersionFromLibs("assertj").substringBeforeLast('.')}/api/",
			"org.opentest4j" to "https://ota4j-team.github.io/opentest4j/docs/$ota4jDocVersion/api/",
			"org.jspecify" to "https://jspecify.dev/docs/api/",
	)
	require(externalModulesWithoutModularJavadoc.values.all { it.endsWith("/") }) {
		"all base URLs must end with a trailing slash: $externalModulesWithoutModularJavadoc"
	}
	val aggregatedJavadocSinceValuesFile = layout.buildDirectory.file("docs/aggregated-javadoc-since-values.txt")

	configure<SpotlessExtension> {
		format("asciidoctor") {
			target("modules/**/*.adoc")
			trimTrailingWhitespace()
			endWithNewline()
		}
	}

	with(tasks) {

		val consoleLauncherTestReportsDir = project.layout.buildDirectory.dir("console-launcher-test-results")
		val consoleLauncherTestEventXmlFiles =
			files(consoleLauncherTestReportsDir.map { it.asFileTree.matching { include("**/open-test-report.xml") } })

		val consoleLauncherTest = register<RunConsoleLauncher>("consoleLauncherTest") {
			args.addAll("execute")
			args.addAll("--scan-classpath")
			args.addAll("--config=junit.platform.reporting.open.xml.enabled=true")
			args.addAll("--config=junit.platform.reporting.open.xml.git.enabled=true")
			args.addAll("--config=junit.platform.output.capture.stdout=true")
			args.addAll("--config=junit.platform.output.capture.stderr=true")
			args.addAll("--config=junit.platform.discovery.issue.severity.critical=warning")
			outputs.dir(consoleLauncherTestReportsDir)
			argumentProviders.add(CommandLineArgumentProvider {
				listOf(
					"--reports-dir=${consoleLauncherTestReportsDir.get()}",
				)
			})
			args.addAll("--include-classname", ".*Tests")
			args.addAll("--include-classname", ".*Demo")
			args.addAll("--exclude-tag", "exclude")
			args.addAll("--exclude-tag", "timeout")

			doFirst {
				consoleLauncherTestReportsDir.get().asFile.deleteRecursively()
			}

			finalizedBy(generateOpenTestHtmlReport)
		}

		generateOpenTestHtmlReport.configure {
			mustRunAfter(consoleLauncherTest)
			inputs.files(consoleLauncherTestEventXmlFiles).withPathSensitivity(RELATIVE).skipWhenEmpty()
			argumentProviders += CommandLineArgumentProvider {
				consoleLauncherTestEventXmlFiles.files.map { it.absolutePath }.toList()
			}
		}

		register<RunConsoleLauncher>("consoleLauncher") {
			hideOutput.set(false)
			outputs.upToDateWhen { false }
		}

		named<Test>("test") {
			include("**/*Demo.class")
			(options as JUnitPlatformOptions).apply {
				includeEngines("junit-vintage")
				includeTags("timeout")
				systemProperty("junit.platform.discovery.issue.severity.critical", "warning")
			}
		}

		named("check") {
			dependsOn(consoleLauncherTest)
		}

		named<JavaCompile>(tools.compileJavaTaskName) {
			options.release.set(25)
		}

		named<Checkstyle>("checkstyleTools") {
			config = resources.text.fromFile(checkstyleConfigDirectory.file("checkstyleMain.xml"))
		}

		val generateConsoleLauncherOptions = register<CaptureJavaExecOutput>("generateConsoleLauncherOptions") {
			classpath.from(standaloneConsoleLauncherClasspath)
			mainClass.set("org.junit.platform.console.ConsoleLauncher")
			args.addAll("--help", "--disable-banner")
			outputFile.set(consoleLauncherOptionsFile)
		}

		val generateConsoleLauncherDiscoverOptions = register<CaptureJavaExecOutput>("generateConsoleLauncherDiscoverOptions") {
			classpath.from(standaloneConsoleLauncherClasspath)
			mainClass.set("org.junit.platform.console.ConsoleLauncher")
			args.addAll("discover", "--help", "--disable-banner")
			outputFile.set(consoleLauncherDiscoverOptionsFile)
		}

		val generateConsoleLauncherExecuteOptions = register<CaptureJavaExecOutput>("generateConsoleLauncherExecuteOptions") {
			classpath.from(standaloneConsoleLauncherClasspath)
			mainClass.set("org.junit.platform.console.ConsoleLauncher")
			args.addAll("execute", "--help", "--disable-banner")
			outputFile.set(consoleLauncherExecuteOptionsFile)
		}

		val generateConsoleLauncherEnginesOptions = register<CaptureJavaExecOutput>("generateConsoleLauncherEnginesOptions") {
			classpath.from(standaloneConsoleLauncherClasspath)
			mainClass.set("org.junit.platform.console.ConsoleLauncher")
			args.addAll("engines", "--help", "--disable-banner")
			outputFile.set(consoleLauncherEnginesOptionsFile)
		}

		val generateApiTables = register<JavaExec>("generateApiTables") {
			classpath = tools.runtimeClasspath
			mainClass.set("org.junit.api.tools.ApiReportGenerator")
			systemProperty("api.moduleNames", modularProjects.map { it.javaModuleName }.sorted().joinToString(","))
			jvmArgumentProviders += ClasspathSystemPropertyProvider("api.modulePath", apiReportClasspath.get())
			val deprecationFile = deprecatedApisTableFile
			val experimentalFile = experimentalApisTableFile
			val maintainedFile = maintainedApisTableFile
			argumentProviders += CommandLineArgumentProvider {
				listOf(
					"DEPRECATED=${deprecationFile.get().asFile.absolutePath}",
					"EXPERIMENTAL=${experimentalFile.get().asFile.absolutePath}",
					"MAINTAINED=${maintainedFile.get().asFile.absolutePath}",
				)
			}
			outputs.cacheIf { true }
			outputs.file(deprecationFile)
			outputs.file(experimentalFile)
			outputs.file(maintainedFile)
		}

		val generateStandaloneConsoleLauncherShadowedArtifactsFile = register<GenerateStandaloneConsoleLauncherShadowedArtifactsFile>("generateStandaloneConsoleLauncherShadowedArtifactsFile") {
			inputJar.fileProvider(standaloneConsoleLauncherClasspath.flatMap { it.elements.map { it.single().asFile } })
			outputFile.set(standaloneConsoleLauncherShadowedArtifactsFile)
		}

		val generateConfigurationParametersLists = register<GenerateConfigurationParametersLists>("generateConfigurationParametersLists") {
			metadataJars.from(apiReportClasspath.get().incoming.artifactView {
				componentFilter { it is ProjectComponentIdentifier }
			}.artifacts.artifactFiles)
			outputFile.set(generatedAsciiDocPath.map { it.file("configuration-parameters-lists.adoc") })
		}

		val plantUml = named<PlantumlTask>("plantUml") {
			fileFormat.set("SVG")
			outputs.cacheIf { true }
		}

		val plantUmlOutputDirectory = plantUml.flatMap { it.outputDirectory }

		val generateAsciidocInputs = register("generateAsciidocInputs") {
			dependsOn(
				generateConsoleLauncherOptions,
				generateConsoleLauncherDiscoverOptions,
				generateConsoleLauncherExecuteOptions,
				generateConsoleLauncherEnginesOptions,
				generateApiTables,
				generateStandaloneConsoleLauncherShadowedArtifactsFile,
				generateConfigurationParametersLists,
				plantUmlOutputDirectory
			)
		}

		val downloadJavadocElementLists = register("downloadJavadocElementLists") {
			outputs.cacheIf { true }

			val targetDir = elementListsDir
			outputs.dir(targetDir).withPropertyName("targetDir")

			val modules = externalModulesWithoutModularJavadoc
			inputs.property("modules", modules)

			val textResourceFactory = resources.text

			doFirst {
				modules.forEach { (moduleName, baseUrl) ->
					val resource = textResourceFactory.fromUri("${baseUrl}element-list")
					targetDir.get().asFile.resolve(moduleName).apply {
						mkdir()
						resolve("element-list").writeText("module:$moduleName\n${resource.asString()}")
					}
				}
			}
		}

		val mergeJavadocSinceValues = register("mergeJavadocSinceValues") {

			val classpath = files(allJavadocSinceValuesClasspath.flatMap { it.elements })
			inputs.files(classpath).withPathSensitivity(PathSensitivity.NONE)

			val outputFile = aggregatedJavadocSinceValuesFile
			outputs.file(outputFile)

			outputs.cacheIf { true }

			doFirst {
				val initialVersions = setOf("1.0", "4.12", "5.0")
				val noPublicItems = setOf("1.3.1", "5.0.3", "5.4.1", "5.11.3")
				val excludes = initialVersions + noPublicItems
				val values = classpath.files.asSequence()
					.flatMap { it.readLines().asSequence() }
					.filter { it.isNotBlank() && it !in excludes }
					.sortedBy { VersionNumber(it) }
					.distinct()
				with(outputFile.get().asFile.toPath()) {
					Files.createDirectories(parent)
					writeLines(values)
				}
			}
		}

		val aggregateJavadocs = register<GenerateJavadoc>("aggregateJavadocs") {
			dependsOn(downloadJavadocElementLists, mergeJavadocSinceValues)

			group = "Documentation"
			description = "Generates aggregated Javadocs"

			overview(layout.projectDirectory.file("src/javadoc/junit-overview.html"))
			addStylesheet(layout.projectDirectory.file("src/javadoc/junit-stylesheet.css"))
			since(aggregatedJavadocSinceValuesFile)

			jvmArgs.add("-Xmx1g")

			val title = "JUnit $version API"
			args.addAll(
					"-locale", "en", // must be the first option
					"-encoding", "UTF-8",
					"-quiet",
					"-doctitle", title,
					"-windowtitle", title,
					"-header", "JUnit",
					"-protected",
					"-splitindex",
					"-Xdoclint:all,-missing",
					"-Werror",
					"-html5",
					"-tag", "apiNote:a:API Note:",
					"-tag", "implNote:a:Implementation Note:",
					"-link", jdkJavadocBaseUrl,
					"-link", "https://junit.org/junit4/javadoc/${requiredVersionFromLibs("junit4")}/",
					"-group", "Jupiter", "org.junit.jupiter*",
					"-group", "Vintage", "org.junit.vintage*",
					"-group", "Platform", "org.junit.platform*",
					"--no-fonts",
					"-use",
					"-notimestamp",
			)

			externalModulesWithoutModularJavadoc.forEach { (moduleName, baseUrl) ->
				linkOffline(baseUrl, elementListsDir.map { it.dir(moduleName) })
			}

			modularProjects.forEach { project ->
				moduleSourcePath(
						project.javaModuleName,
						javadocSourcePath.get().incoming.artifactView {
							componentFilter { it is ProjectComponentIdentifier && it.projectPath == project.path }
						}.files
				)
			}

			sourceFiles.from(javadocSourcePath.get().incoming.files.asFileTree.matching {
				include("**/*.java")
			})

			classpath.from(javadocApiClasspath, javadocRuntimeClasspath)

			args.addAll(
				"--module", modularProjects.joinToString(",") { it.javaModuleName },
				"--add-modules", "info.picocli,org.opentest4j.reporting.events,de.siegmar.fastcsv,jakarta.json,owasp.java.html.sanitizer",
				"--add-reads", "org.junit.platform.console=info.picocli",
				"--add-reads", "org.junit.platform.reporting=org.opentest4j.reporting.events",
				"--add-reads", "org.junit.jupiter.params=de.siegmar.fastcsv",
				"--add-reads", "org.junit.platform.configuration.processor=jakarta.json",
				"--add-reads", "org.junit.platform.configuration.processor=owasp.java.html.sanitizer",
			)

			outputDirectory.set(layout.buildDirectory.dir("docs/javadoc"))
		}

		val fixJavadoc = register<Copy>("fixJavadoc") {
			dependsOn(aggregateJavadocs)
			group = "Documentation"
			description = "Fix links to external API specs in the locally aggregated Javadoc HTML files"

			val inputDir = aggregateJavadocs.flatMap { it.outputDirectory }
			val modules = externalModulesWithoutModularJavadoc
			inputs.property("externalModulesWithoutModularJavadoc", modules)
			from(inputDir.map { it.file("element-list") }) {
				// For compatibility with pre JDK 10 versions of the Javadoc tool
				rename { "package-list" }
			}
			val targetUrl = provider { project.version.toString().replace("-SNAPSHOT", "") }
				.map { version ->
					if (buildParameters.ci)
						"https://docs.junit.org/$version"
					else
						antoraSiteDir.get().asFile.toURI().resolve(version).toString()
				}
			from(inputDir) {
				filesMatching("**/*.html") {
					val favicon =
						"""
							<link rel="icon" type="image/png" href="https://junit.org/assets/img/junit-diamond.png">
							<link rel="icon" type="image/svg+xml" href="https://junit.org/assets/img/junit-diamond-adaptive.svg" sizes="any">
							""".trimIndent()

					filter { line ->
						var result = if (line.startsWith("<head>")) line.replace("<head>", "<head>$favicon") else line
						modules.forEach { (moduleName, baseUrl) ->
							result = result.replace("${baseUrl}$moduleName/", baseUrl)
						}

						result = result.replace("https://docs.junit.org/current", targetUrl.get())

						return@filter result
					}
				}
				filesMatching("**/stylesheet.css") {
					// Remove invalid import of `dejavu.css` due to `javadoc --no-fonts`
					filter { line -> if (line.startsWith("@import url('fonts/")) null else line }
				}
			}
			into(layout.buildDirectory.dir("docs/fixedJavadoc"))
		}

		register<Sync>("prepareGitHubAttestation") {
			val buildRevision = project.buildMetadata.map { it.buildRevision.substring(0, 7) }
			from(attestationClasspath)
			into(layout.buildDirectory.dir("attestation"))
			rename { fileName ->
				"(.*)-SNAPSHOT.jar".toRegex().replace(fileName) {
					"${it.groupValues[1]}-SNAPSHOT+${buildRevision.get()}.jar"
				}
			}
		}

		named<GenerateAntoraYmlTask>("generateAntoraYml") {
			asciidocAttributes.putAll(provider {
				mapOf(
					"version" to project.version,
					"junit4-version" to requiredVersionFromLibs("junit4"),
					"apiguardian-version" to requiredVersionFromLibs("apiguardian"),
					"ota4j-version" to requiredVersionFromLibs("opentest4j"),
					"surefire-version" to requiredVersionFromLibs("surefire"),
					"maven-compiler-version" to requiredVersionFromLibs("mavenCompiler"),
					"release-branch" to releaseBranch,
					"jdk-javadoc-base-url" to jdkJavadocBaseUrl
				)
			})
		}

		named("generateAntoraResources") {
			dependsOn(generateAsciidocInputs, fixJavadoc, named("compileTestJava"))
		}
	}
}
